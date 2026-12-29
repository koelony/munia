//! Own a thread-affine audio client without waiting indefinitely for a
//! driver during setup or teardown. Audio never passes through this worker's
//! control channels.
use super::Session;
use std::sync::{
    mpsc::{sync_channel, Receiver, SyncSender},
    Arc,
};
use std::time::Duration;

pub(super) struct Worker {
    stop: SyncSender<()>,
    done: Receiver<()>,
}

impl Worker {
    pub(super) fn start<E>(
        session: Arc<Session>,
        name: &'static str,
        error: &'static str,
        run: impl FnOnce(Arc<Session>, SyncSender<()>, Receiver<()>) -> Result<(), E> + Send + 'static,
    ) -> Result<Self, String> {
        let (ready, started) = sync_channel(1);
        let (stop, stopped) = sync_channel(1);
        let (finish, done) = sync_channel(1);
        std::thread::Builder::new()
            .name(name.into())
            .spawn(move || {
                if run(session.clone(), ready, stopped).is_err() {
                    session.fail();
                }
                let _ = finish.try_send(());
            })
            .map_err(|_| error)?;
        let worker = Self { stop, done };
        started
            .recv_timeout(Duration::from_secs(8))
            .map_err(|_| error)?;
        Ok(worker)
    }
}

impl Drop for Worker {
    fn drop(&mut self) {
        let _ = self.stop.try_send(());
        let _ = self.done.recv_timeout(Duration::from_millis(200));
    }
}
