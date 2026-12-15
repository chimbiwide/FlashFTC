use std::env;
use std::process::ExitCode;

use flashftc_native::term::Style;

fn main() -> ExitCode {
    let args: Vec<String> = env::args().skip(1).collect();
    match flashftc_native::cli::run(&args) {
        Ok(()) => ExitCode::SUCCESS,
        Err(err) => {
            let style = Style::detect_stderr();
            eprintln!("{} {}", style.bold_red("Error:"), err.message);
            if let Some(details) = err.details {
                if !details.trim().is_empty() {
                    eprintln!("{details}");
                }
            }
            ExitCode::FAILURE
        }
    }
}
