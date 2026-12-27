#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod app;
mod models;
mod player;
mod qr_pairing;
mod xtream;

use eframe::egui;

fn main() -> eframe::Result<()> {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_inner_size([1280.0, 760.0])
            .with_min_inner_size([920.0, 580.0])
            .with_title(format!("Welington IPTV Player v{}", env!("CARGO_PKG_VERSION"))),
        ..Default::default()
    };

    eframe::run_native(
        "Welington IPTV Player",
        options,
        Box::new(|cc| Ok(Box::new(app::IptvApp::new(cc)))),
    )
}
