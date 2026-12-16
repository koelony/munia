//! Offline contrast cases for the last step of plain dictation. A clean result
//! and a translation share one input, so always falling back cannot pass.
use munia_lib::llm::output_guard::changed_language;

#[derive(serde::Deserialize)]
struct Case {
    group: String,
    input: String,
    accept: String,
    reject: String,
}

#[test]
fn language_drift_contrasts() {
    let cases = include_str!("../../../../evals/drift.jsonl");
    for (i, line) in cases.lines().enumerate() {
        let case: Case = serde_json::from_str(line).unwrap();
        let label = format!("{} at drift.jsonl line {}", case.group, i + 1);
        assert!(
            !changed_language(&case.input, &case.accept),
            "false rejection: {label}"
        );
        assert!(
            changed_language(&case.input, &case.reject),
            "missed drift: {label}"
        );
    }
}
