#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.iter().any(|arg| arg == "--mcp-stdio") {
        if let Err(err) = pacergrip_app_lib::run_mcp_stdio_cli() {
            eprintln!("[pacer-mcp] stdio server exited with error: {err}");
            std::process::exit(1);
        }
        return;
    }
    if let Some(exit_code) = pacergrip_app_lib::try_run_headless_cli(&args) {
        std::process::exit(exit_code);
    }
    pacergrip_app_lib::run();
}
