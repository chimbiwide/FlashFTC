//! Subtle, zero-dependency ANSI terminal styling with automatic TTY & `NO_COLOR` detection.
//!
//! Colors are automatically disabled whenever:
//! - stdout/stderr is not a TTY (`!IsTerminal::is_terminal()`),
//! - `NO_COLOR` is set to any non-empty value (per <https://no-color.org/>),
//! - `TERM` is `"dumb"`.

use std::env;
use std::io::{self, IsTerminal};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Style {
    pub enabled: bool,
}

impl Style {
    pub const fn plain() -> Self {
        Self { enabled: false }
    }

    pub const fn ansi() -> Self {
        Self { enabled: true }
    }

    pub fn detect_stdout() -> Self {
        Self {
            enabled: should_use_color(
                io::stdout().is_terminal(),
                env::var("NO_COLOR").ok().as_deref(),
                env::var("TERM").ok().as_deref(),
            ),
        }
    }

    pub fn detect_stderr() -> Self {
        Self {
            enabled: should_use_color(
                io::stderr().is_terminal(),
                env::var("NO_COLOR").ok().as_deref(),
                env::var("TERM").ok().as_deref(),
            ),
        }
    }

    pub fn green(self, text: &str) -> String {
        self.wrap("32", text)
    }

    pub fn bold_green(self, text: &str) -> String {
        self.wrap("1;32", text)
    }

    pub fn yellow(self, text: &str) -> String {
        self.wrap("33", text)
    }

    pub fn bold_yellow(self, text: &str) -> String {
        self.wrap("1;33", text)
    }

    pub fn red(self, text: &str) -> String {
        self.wrap("31", text)
    }

    pub fn bold_red(self, text: &str) -> String {
        self.wrap("1;31", text)
    }

    pub fn cyan(self, text: &str) -> String {
        self.wrap("36", text)
    }

    pub fn bold(self, text: &str) -> String {
        self.wrap("1", text)
    }

    pub fn dim(self, text: &str) -> String {
        self.wrap("2", text)
    }

    fn wrap(self, code: &str, text: &str) -> String {
        if !self.enabled || text.is_empty() {
            text.to_owned()
        } else {
            format!("\x1b[{code}m{text}\x1b[0m")
        }
    }
}

/// Pure color-enable decision function (no process-global state, deterministic in unit tests).
pub fn should_use_color(is_tty: bool, no_color: Option<&str>, term: Option<&str>) -> bool {
    if !is_tty {
        return false;
    }
    if let Some(nc) = no_color {
        if !nc.is_empty() {
            return false;
        }
    }
    if let Some(t) = term {
        if t.eq_ignore_ascii_case("dumb") {
            return false;
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn disables_color_when_not_tty_or_no_color_or_dumb_term() {
        assert!(should_use_color(true, None, Some("xterm-256color")));
        assert!(should_use_color(true, Some(""), Some("xterm-256color")));
        assert!(!should_use_color(false, None, Some("xterm-256color")));
        assert!(!should_use_color(true, Some("1"), Some("xterm-256color")));
        assert!(!should_use_color(true, Some("true"), None));
        assert!(!should_use_color(true, None, Some("dumb")));
        assert!(!should_use_color(true, None, Some("DUMB")));
    }

    #[test]
    fn plain_style_emits_zero_ansi_escape_sequences() {
        let s = Style::plain();
        assert_eq!(s.green("APPLIED"), "APPLIED");
        assert_eq!(s.bold_green("DELTA APPLIED"), "DELTA APPLIED");
        assert_eq!(s.yellow("QUEUED"), "QUEUED");
        assert_eq!(s.bold_yellow("WARN"), "WARN");
        assert_eq!(s.red("ERROR"), "ERROR");
        assert_eq!(s.bold_red("FAIL"), "FAIL");
        assert_eq!(s.cyan("USB: 123"), "USB: 123");
        assert_eq!(s.bold("title"), "title");
        assert_eq!(s.dim("(src 1ms)"), "(src 1ms)");
        assert!(!s.bold_green("APPLIED").contains('\x1b'));
    }

    #[test]
    fn ansi_style_wraps_non_empty_text_and_skips_empty() {
        let s = Style::ansi();
        assert_eq!(s.bold_green("APPLIED"), "\x1b[1;32mAPPLIED\x1b[0m");
        assert_eq!(s.yellow("QUEUED"), "\x1b[33mQUEUED\x1b[0m");
        assert_eq!(s.bold_red("ERROR"), "\x1b[1;31mERROR\x1b[0m");
        assert_eq!(s.dim("12ms"), "\x1b[2m12ms\x1b[0m");
        assert_eq!(s.green(""), "");
    }
}
