use std::env;
use std::process::ExitCode;

fn main() -> ExitCode {
    let args: Vec<String> = env::args().skip(1).collect();
    match flashftc_native::cli::run(&args) {
        Ok(()) => ExitCode::SUCCESS,
        Err(err) => {
            eprintln!("Error: {}", err.message);
            if let Some(details) = err.details {
                if !details.trim().is_empty() {
                    eprintln!("{details}");
                }
            }
            ExitCode::FAILURE
        }
    }
}
