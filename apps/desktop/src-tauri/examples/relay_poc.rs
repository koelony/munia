//! Standalone development Host and WAV sender. See docs/relay-asr-poc.md.
use std::collections::HashSet;
use std::fs::File;
use std::io::Read;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use anyhow::{anyhow, bail, ensure, Context, Result};
use clap::{Args, Parser, Subcommand};
use koel_connect::{
    EndpointAddr, EndpointId, HandlerError, Node, Path as NetworkPath, RelayUrl, SecretKey,
    Transport,
};
use oratype_lib::stt::{
    builtin::engine,
    silence::{accept_transcript, VoiceActivity},
};
use tokio::sync::Semaphore;

const SAMPLE_RATE: u32 = 16_000;
const MAX_PCM_BYTES: usize = SAMPLE_RATE as usize * 2 * 15;
const WAV_HEADER_BYTES: usize = 44;
// WAVE, 16-byte fmt chunk, PCM mono, 16 kHz, 32 kB/s, 2 bytes/frame, 16 bits, data.
const WAV_FORMAT: &[u8] = b"WAVEfmt \x10\0\0\0\x01\0\x01\0\x80\x3e\0\0\0\x7d\0\0\x02\0\x10\0data";

#[derive(Parser)]
#[command(about = "Test Munia's local speech recognition over KoelRelay")]
struct Cli {
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    /// Warm Munia's built-in Whisper model and serve approved clients.
    Host {
        #[arg(long)]
        identity: PathBuf,
        #[arg(long)]
        model: PathBuf,
        #[arg(long, required = true)]
        allow: Vec<EndpointId>,
        #[command(flatten)]
        network: Network,
    },
    /// Send a canonical WAV and print the returned transcript.
    Request {
        #[arg(long)]
        identity: PathBuf,
        #[arg(long)]
        host: EndpointId,
        #[arg(long, requires = "lan")]
        direct: Option<SocketAddr>,
        #[arg(long)]
        wav: PathBuf,
        #[command(flatten)]
        network: Network,
    },
}

#[derive(Args)]
#[group(required = true, multiple = false)]
struct Network {
    /// Bind direct QUIC to this concrete local socket with no relay or discovery.
    #[arg(long)]
    lan: Option<SocketAddr>,
    /// Use this HTTPS relay exclusively.
    #[arg(long)]
    relay: Option<RelayUrl>,
}

impl Network {
    fn transport(self) -> Result<Transport> {
        if let Some(bind) = self.lan {
            ensure!(
                !bind.ip().is_unspecified() && !bind.ip().is_multicast(),
                "LAN needs a concrete local address"
            );
            return Ok(Transport::Lan { bind });
        }
        Ok(Transport::RelayOnly {
            url: self.relay.context("missing relay URL")?,
        })
    }
}

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_writer(std::io::stderr)
        .init();
    match Cli::parse().command {
        Command::Host {
            identity,
            model,
            allow,
            network,
        } => {
            serve(
                &identity,
                model,
                allow.into_iter().collect(),
                network.transport()?,
            )
            .await
        }
        Command::Request {
            identity,
            host,
            direct,
            wav,
            network,
        } => request(&identity, host, direct, &wav, network.transport()?).await,
    }
}

fn read_identity(path: &Path) -> Result<SecretKey> {
    let mut file = File::open(path).with_context(|| format!("open identity {}", path.display()))?;
    let metadata = file.metadata()?;
    ensure!(
        metadata.is_file() && metadata.len() == 32,
        "expected a 32-byte identity file"
    );
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        ensure!(
            metadata.permissions().mode() & 0o077 == 0,
            "identity file must be owner-only (chmod 600)"
        );
    }
    let mut secret = [0; 32];
    file.read_exact(&mut secret)?;
    Ok(SecretKey::from_bytes(&secret))
}

async fn serve(
    identity: &Path,
    model: PathBuf,
    allowed: HashSet<EndpointId>,
    transport: Transport,
) -> Result<()> {
    let secret = read_identity(identity)?;
    let model = Arc::new(model.canonicalize().context("open local Whisper model")?);
    let result = serve_with_model(secret, model, allowed, transport).await;
    // Metal requires dropping the model before process exit, even after a bind error.
    tokio::task::spawn_blocking(|| engine().unload()).await?;
    result
}

async fn serve_with_model(
    secret: SecretKey,
    model: Arc<PathBuf>,
    allowed: HashSet<EndpointId>,
    transport: Transport,
) -> Result<()> {
    let preload = Arc::clone(&model);
    tokio::task::spawn_blocking(move || engine().preload(&preload))
        .await?
        .map_err(|err| anyhow!(err))?;

    let node = Node::bind(secret, transport).await?;
    let inference = Arc::new(Semaphore::new(1));
    let host = node.serve(allowed, move |_peer, wav| {
        let model = Arc::clone(&model);
        let inference = Arc::clone(&inference);
        async move {
            let pcm = canonical_pcm(&wav).ok_or(HandlerError)?;
            // Dropping a timed-out handler cannot cancel native inference. Keep the
            // permit with that job so subsequent requests do not queue behind it.
            let permit = inference.try_acquire_owned().map_err(|_| HandlerError)?;
            let activity = VoiceActivity::measure(pcm, SAMPLE_RATE);
            if !activity.has_speech() {
                return Ok(Vec::new());
            }
            tokio::task::spawn_blocking(move || {
                let _permit = permit;
                let result = engine()
                    .transcribe(&model, &wav[WAV_HEADER_BYTES..], None, None)
                    .map_err(|err| {
                        tracing::warn!("Local ASR failed: {err}");
                        HandlerError
                    })?;
                let text = accept_transcript("Munia Relay", &activity, Some(result.text));
                Ok(text.unwrap_or_default().into_bytes())
            })
            .await
            .map_err(|err| {
                tracing::warn!("Local ASR worker failed: {err}");
                HandlerError
            })?
        }
    });
    println!(
        "ready host={} locators={:?}",
        host.addr().id,
        host.addr().addrs
    );
    let signal = shutdown_signal().await;
    host.shutdown().await?;
    Ok(signal?)
}

async fn shutdown_signal() -> std::io::Result<()> {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{signal, SignalKind};
        let mut terminate = signal(SignalKind::terminate())?;
        tokio::select! {
            interrupt = tokio::signal::ctrl_c() => interrupt,
            _ = terminate.recv() => Ok(()),
        }
    }
    #[cfg(not(unix))]
    tokio::signal::ctrl_c().await
}

async fn request(
    identity: &Path,
    host: EndpointId,
    direct: Option<SocketAddr>,
    wav: &Path,
    transport: Transport,
) -> Result<()> {
    let (target, expected_path) = match (&transport, direct) {
        (Transport::Lan { .. }, Some(addr)) => (
            EndpointAddr::new(host).with_ip_addr(addr),
            NetworkPath::Direct,
        ),
        (Transport::RelayOnly { url }, None) => (
            EndpointAddr::new(host).with_relay_url(url.clone()),
            NetworkPath::Relay,
        ),
        _ => bail!("specify the host socket with --direct in LAN mode"),
    };
    let mut audio = Vec::new();
    File::open(wav)?
        .take((WAV_HEADER_BYTES + MAX_PCM_BYTES + 1) as u64)
        .read_to_end(&mut audio)?;
    ensure!(
        canonical_pcm(&audio).is_some(),
        "expected a canonical PCM16 mono 16 kHz WAV, up to 15 s"
    );
    let node = Node::bind(read_identity(identity)?, transport).await?;
    let result = async {
        let mut session = node.connect(target).await?;
        let started = std::time::Instant::now();
        let transcript = String::from_utf8(session.request(&audio).await?)?;
        ensure!(
            session.selected_path() == Some(expected_path),
            "unexpected iroh path: {:?}",
            session.selected_path()
        );
        eprintln!(
            "path={expected_path:?} request_ms={}",
            started.elapsed().as_millis()
        );
        println!("{transcript}");
        Ok(())
    }
    .await;
    node.close().await;
    result
}

fn canonical_pcm(wav: &[u8]) -> Option<&[u8]> {
    let pcm = wav.get(WAV_HEADER_BYTES..)?;
    if pcm.is_empty() || pcm.len() > MAX_PCM_BYTES || pcm.len() % 2 != 0 {
        return None;
    }
    let data_size = pcm.len() as u32;
    (wav[..4] == *b"RIFF"
        && wav[4..8] == (36 + data_size).to_le_bytes()
        && &wav[8..40] == WAV_FORMAT
        && wav[40..44] == data_size.to_le_bytes())
    .then_some(pcm)
}

#[cfg(test)]
mod tests {
    use super::*;
    use oratype_lib::stt::whisper_compat::WhisperCompatProvider;

    #[test]
    fn accepts_munia_wav_up_to_exactly_fifteen_seconds() {
        let pcm = vec![17; MAX_PCM_BYTES];
        let wav = WhisperCompatProvider::build_wav(&pcm, SAMPLE_RATE);
        assert_eq!(canonical_pcm(&wav), Some(pcm.as_slice()));
        for invalid_len in [0, 1, MAX_PCM_BYTES + 2] {
            let wav = WhisperCompatProvider::build_wav(&vec![0; invalid_len], SAMPLE_RATE);
            assert!(canonical_pcm(&wav).is_none());
        }
    }

    #[test]
    fn rejects_bad_sizes_and_noncanonical_format() {
        let wav = WhisperCompatProvider::build_wav(&[0; 12], SAMPLE_RATE);
        for index in [0, 4, 16, 20, 22, 24, 28, 32, 34, 36, 40] {
            let mut damaged = wav.clone();
            damaged[index] ^= 1;
            assert!(canonical_pcm(&damaged).is_none());
        }
        assert!(canonical_pcm(&wav[..43]).is_none());
        assert!(canonical_pcm(&wav[..wav.len() - 2]).is_none());
        let mut trailing = wav;
        trailing.extend([0, 0]);
        assert!(canonical_pcm(&trailing).is_none());
    }
}
