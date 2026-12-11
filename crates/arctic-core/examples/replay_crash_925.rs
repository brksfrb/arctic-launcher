use arctic_core::crash::Report;

fn main() {
    let source = std::fs::read_to_string("/tmp/crash925.log").unwrap();
    let report = Report::build(
        "1.20.1",
        "Fabric",
        "Game exited with code -805306369 (0xCFFFFFFF)",
        &source.lines().collect::<Vec<_>>(),
        &[],
        None,
        None,
    );
    let title_ok = report.title == "Minecraft's integrated server stalled";
    let sections = report.log.split("\n---- first error ----\n").skip(1);
    let mut count = 0;
    for section in sections {
        let body = section.split("\n---- ").next().unwrap();
        assert!(!body.contains("Status: 401") && !body.contains("Unknown item"));
        assert_eq!(body.lines().next(), Some("[08:50:30] [ModernFix integrated server watchdog/ERROR]: A single server tick has taken 44448, more than 40000 milliseconds"));
        count += 1;
    }
    assert!(title_ok);
    assert_eq!(count, 1);
    assert!(report.log.contains("Status: 401"));
    assert!(report.log.contains("Unknown item"));
    println!("Verified the real #925 bundle title, single watchdog summary, and both noise lines in log context.");
}
