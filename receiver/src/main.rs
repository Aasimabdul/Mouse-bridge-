//! Bridge receiver: a tiny background Windows server for the Bridge Android app.
//!
//!   --service    run by Windows; starts `--agent` as SYSTEM where the screen is
//!   --adb        keeps `adb reverse` set up, as the signed-in user
//!   (no flags)   run without the service (unlocked desktop only)
//!   --stop       stop that instance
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
