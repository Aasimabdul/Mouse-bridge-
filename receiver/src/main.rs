//! Bridge receiver: a tiny background Windows server for the Bridge Android app.
//!
//!   (no flags)   start in the background (single instance, tray icon)
//!   --stop       stop the running instance
//!   --wifi-on    allow Wi-Fi and show the PIN
#![cfg_attr(windows, windows_subsystem = "windows")]

#[cfg(windows)]
mod win;

#[cfg(windows)]
fn main() {
    win::run();
}

#[cfg(not(windows))]
fn main() {
    eprintln!("Bridge receiver runs on Windows only.");
}
