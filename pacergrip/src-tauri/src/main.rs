#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
    if std::env::args().any(|arg| arg == "--mcp-stdio") {
        if let Err(err) = pacergrip_app_lib::run_mcp_stdio_cli() {
            eprintln!("[pacer-mcp] stdio server exited with error: {err}");
            std::process::exit(1);
        }
        return;
    }
    pacergrip_app_lib::run();
}
