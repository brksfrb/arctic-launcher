//! How long each part of a launch took, for the launcher log: every slow start reported by a
//! player says by itself where the time went.

use std::time::{Duration, Instant};

/// Times consecutive steps on one thread.
pub struct StepTimer {
    start: Instant,
    last: Instant,
    steps: Vec<(String, Duration)>,
}

impl Default for StepTimer {
    fn default() -> Self {
        Self::new()
    }
}

impl StepTimer {
    pub fn new() -> Self {
        let now = Instant::now();
        Self {
            start: now,
            last: now,
            steps: Vec::new(),
        }
    }

    /// What ran since the step before (or the start) was `name`.
    pub fn step(&mut self, name: &str) {
        let now = Instant::now();
        let took = now - self.last;
        log::debug!("[startup] step: {name} {} ms", took.as_millis());
        self.steps.push((name.to_owned(), took));
        self.last = now;
    }

    /// Steps that ran on another thread while `during` did: listed after it, with how long this
    /// thread then still waited for them (`waiting`).
    pub fn alongside(&mut self, during: &str, other: StepTimer, waiting: &str) {
        self.steps.extend(
            other
                .steps
                .into_iter()
                .map(|(step, took)| (format!("during {during}: {step}"), took)),
        );
        self.step(waiting);
    }

    pub fn total(&self) -> Duration {
        self.start.elapsed()
    }

    /// `<what> in <total>ms: <step> <n>ms, ...`
    pub fn summary(&self, what: &str) -> String {
        let steps: Vec<String> = self
            .steps
            .iter()
            .map(|(step, took)| format!("{step} {}ms", took.as_millis()))
            .collect();
        format!(
            "{what} in {}ms: {}",
            self.total().as_millis(),
            steps.join(", ")
        )
    }

    pub fn done(&self, what: &str) {
        log::info!("{}", self.summary(what));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn steps_are_listed_in_order_with_those_of_another_thread() {
        let mut timer = StepTimer::new();
        std::thread::sleep(Duration::from_millis(20));
        timer.step("files");
        let mut other = StepTimer::new();
        other.step("mods");
        timer.alongside("files", other, "waiting");
        let names: Vec<&str> = timer.steps.iter().map(|(name, _)| name.as_str()).collect();
        assert_eq!(names, ["files", "during files: mods", "waiting"]);
        assert!(timer.steps[0].1 >= Duration::from_millis(20));
        assert!(timer.total() >= timer.steps[0].1);
        let summary = timer.summary("ready");
        assert!(summary.starts_with("ready in "), "{summary}");
        assert!(summary.contains("ms: files "), "{summary}");
    }
}
