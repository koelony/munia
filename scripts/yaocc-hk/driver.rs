// The runner copies the two Munia source revisions beside this file.
mod current;
mod neural;
mod previous;

use ferrous_opencc::{config::BuiltinConfig, OpenCC};
use std::io::{self, BufRead, BufWriter, Write};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let t2s = OpenCC::from_config(BuiltinConfig::T2s)?;
    let s2hk = OpenCC::from_config(BuiltinConfig::S2hk)?;
    let neural_model = yaocc::Converter::bundled();
    let mut out = BufWriter::new(io::stdout().lock());
    for line in io::stdin().lock().lines() {
        let (script, gold_or_input): (String, String) = serde_json::from_str(&line?)?;
        let input = if matches!(script.as_str(), "roundtrip" | "tune") {
            t2s.convert(&gold_or_input)
        } else {
            gold_or_input
        };
        let language = match script.as_str() {
            "hk" | "roundtrip" | "tune" => "yue-HK",
            "taiwan" => "zh-TW",
            "simplified" => "zh-Hans",
            _ => return Err(format!("unknown script {script}").into()),
        };
        let old = previous::convert(
            &input,
            previous::ChineseScript::for_language(language).unwrap(),
        );
        let new = current::convert(
            &input,
            current::ChineseScript::for_language(language).unwrap(),
        );
        if script == "tune" {
            serde_json::to_writer(
                &mut out,
                &(&input, s2hk.convert(&input), neural_model.s2hk(&input)),
            )?;
        } else {
            let neural = neural::convert(
                &input,
                neural::ChineseScript::for_language(language).unwrap(),
            );
            serde_json::to_writer(&mut out, &(old, neural, new))?;
        }
        writeln!(out)?;
    }
    Ok(())
}
