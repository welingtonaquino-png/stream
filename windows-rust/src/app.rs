use crate::models::{
    load_catalog_cache, load_config, network_family_key, network_family_label, normalize_search,
    save_catalog_cache, save_config, AccountStatus, AppConfig, CatalogCache, Category, Credentials,
    EpgEntry, EpisodeItem, ImdbInfo, SavedProfile, SectionTab, StreamItem, StreamKind, ThemeMode,
    WinUpdateInfo,
};
use crate::player::MpvController;
use crate::qr_pairing::{self, QrPairingHandle, QrPayload};
use crate::xtream;
use eframe::egui;
use std::collections::{HashMap, HashSet};
use std::sync::mpsc::{self, Receiver, Sender};
use std::time::{Duration, Instant};

enum BgEvent {
    LoginOk(Credentials, AccountStatus),
    LoginErr(String),
    SyncOk(CatalogCache),
    SyncErr(String),
    EpgLoaded(String, Option<String>, Vec<EpgEntry>),
    SeriesLoaded(String, String, Vec<EpisodeItem>),
    SeriesErr(String),
    ImdbLoaded(ImdbInfo),
    ImdbErr(String),
    UpdateFound(WinUpdateInfo),
    UpdateNone,
}

struct Palette {
    bg: egui::Color32,
    panel: egui::Color32,
    card: egui::Color32,
    accent: egui::Color32,
    text: egui::Color32,
    muted: egui::Color32,
}

fn palette_for(mode: ThemeMode) -> Palette {
    match mode {
        ThemeMode::Amoled => Palette {
            bg: egui::Color32::from_rgb(0, 0, 0),
            panel: egui::Color32::from_rgb(10, 10, 10),
            card: egui::Color32::from_rgb(20, 20, 20),
            accent: egui::Color32::from_rgb(229, 231, 235),
            text: egui::Color32::from_rgb(248, 250, 252),
            muted: egui::Color32::from_rgb(156, 163, 175),
        },
        ThemeMode::Cinema => Palette {
            bg: egui::Color32::from_rgb(15, 6, 8),
            panel: egui::Color32::from_rgb(24, 10, 13),
            card: egui::Color32::from_rgb(38, 16, 20),
            accent: egui::Color32::from_rgb(239, 68, 68),
            text: egui::Color32::from_rgb(248, 250, 252),
            muted: egui::Color32::from_rgb(203, 168, 173),
        },
        ThemeMode::Sky => Palette {
            bg: egui::Color32::from_rgb(7, 13, 25),
            panel: egui::Color32::from_rgb(12, 22, 42),
            card: egui::Color32::from_rgb(19, 31, 56),
            accent: egui::Color32::from_rgb(56, 189, 248),
            text: egui::Color32::from_rgb(241, 245, 249),
            muted: egui::Color32::from_rgb(148, 163, 184),
        },
    }
}

pub struct IptvApp {
    config: AppConfig,
    catalog: CatalogCache,
    player: MpvController,

    tx: Sender<BgEvent>,
    rx: Receiver<BgEvent>,
    qr_tx: Sender<QrPayload>,
    qr_rx: Receiver<QrPayload>,

    // Login inputs
    input_server: String,
    input_user: String,
    input_pass: String,
    input_m3u: String,
    show_login: bool,
    show_m3u_box: bool,
    show_password: bool,
    qr_pull_url: String,

    // QR Pairing Modal
    show_qr_modal: bool,
    qr_handle: Option<QrPairingHandle>,
    qr_texture: Option<egui::TextureHandle>,
    qr_status: String,

    // UI state
    active_tab: SectionTab,
    selected_category_id: String,
    search_query: String,
    is_busy: bool,
    status_line: String,
    account_status: Option<AccountStatus>,

    // EPG caches
    epg_by_channel: HashMap<String, Vec<EpgEntry>>,
    epg_by_family: HashMap<String, Vec<EpgEntry>>,
    selected_live_id: Option<String>,
    selected_live_name: String,

    // Series modal
    active_series_title: Option<String>,
    active_series_episodes: Vec<EpisodeItem>,
    selected_season: u32,

    // IMDb modal
    imdb_modal: Option<ImdbInfo>,

    // Sleep Timer
    sleep_deadline: Option<Instant>,

    // Settings / Update state
    show_settings: bool,
    update_available: Option<WinUpdateInfo>,
}

impl IptvApp {
    pub fn new(cc: &eframe::CreationContext<'_>) -> Self {
        let config = load_config();
        let catalog = load_catalog_cache();
        let (tx, rx) = mpsc::channel();
        let (qr_tx, qr_rx) = mpsc::channel();

        let (input_server, input_user, input_pass, show_login) = match &config.creds {
            Some(c) if !c.is_m3u() => (c.server.clone(), c.username.clone(), c.password.clone(), false),
            Some(_) => (String::new(), String::new(), String::new(), false),
            None => (String::new(), String::new(), String::new(), true),
        };

        let mut app = Self {
            config,
            catalog,
            player: MpvController::default(),
            tx,
            rx,
            qr_tx,
            qr_rx,
            input_server,
            input_user,
            input_pass,
            input_m3u: String::new(),
            show_login,
            show_m3u_box: false,
            show_password: false,
            qr_pull_url: String::new(),
            show_qr_modal: false,
            qr_handle: None,
            qr_texture: None,
            qr_status: String::new(),
            active_tab: SectionTab::Live,
            selected_category_id: "__ALL__".to_string(),
            search_query: String::new(),
            is_busy: false,
            status_line: "Pronto.".to_string(),
            account_status: None,
            epg_by_channel: HashMap::new(),
            epg_by_family: HashMap::new(),
            selected_live_id: None,
            selected_live_name: String::new(),
            active_series_title: None,
            active_series_episodes: Vec::new(),
            selected_season: 1,
            imdb_modal: None,
            sleep_deadline: None,
            show_settings: false,
            update_available: None,
        };

        app.apply_theme(&cc.egui_ctx);
        app.trigger_update_check();

        if let Some(creds) = app.config.creds.clone() {
            if app.catalog.live_streams.is_empty() {
                app.trigger_sync(creds.clone());
            }
            app.trigger_account_check(creds);
        }

        app
    }

    fn apply_theme(&self, ctx: &egui::Context) {
        let p = palette_for(self.config.theme);
        let mut visuals = egui::Visuals::dark();
        visuals.window_fill = p.panel;
        visuals.panel_fill = p.bg;
        visuals.faint_bg_color = p.card;
        visuals.extreme_bg_color = p.panel;
        visuals.selection.bg_fill = p.accent;
        visuals.selection.stroke = egui::Stroke::new(1.0, egui::Color32::BLACK);
        ctx.set_visuals(visuals);
    }

    fn open_qr_pairing(&mut self, ctx: &egui::Context) {
        self.stop_qr_pairing();
        let export_cfg = self.config.creds.as_ref().map(|_| self.config.clone());
        match qr_pairing::start_qr_server(export_cfg, self.qr_tx.clone()) {
            Ok(handle) => {
                if let Some(img) = qr_pairing::build_qr_color_image(&handle.pair_url) {
                    let tex = ctx.load_texture("qr_pairing", img, egui::TextureOptions::NEAREST);
                    self.qr_texture = Some(tex);
                }
                self.qr_status = format!(
                    "Aponte a câmera do celular ou o app Welington IPTV Mobile para o QR Code.\nEndereço local: {}",
                    handle.pair_url
                );
                self.qr_handle = Some(handle);
                self.show_qr_modal = true;
            }
            Err(e) => {
                self.status_line = e;
            }
        }
    }

    fn stop_qr_pairing(&mut self) {
        if let Some(h) = self.qr_handle.take() {
            h.stop();
        }
        self.qr_texture = None;
        self.show_qr_modal = false;
    }

    fn trigger_update_check(&self) {
        let tx = self.tx.clone();
        let repo = self.config.update_repo.clone();
        let current = env!("CARGO_PKG_VERSION").to_string();
        std::thread::spawn(move || {
            let client = xtream::build_client();
            if let Ok(Some(info)) = xtream::check_windows_update(&client, &repo, &current) {
                let _ = tx.send(BgEvent::UpdateFound(info));
            } else {
                let _ = tx.send(BgEvent::UpdateNone);
            }
        });
    }

    fn trigger_account_check(&self, creds: Credentials) {
        let tx = self.tx.clone();
        std::thread::spawn(move || {
            let client = xtream::build_client();
            if let Ok((resolved, st)) = xtream::authenticate(&client, &creds) {
                let _ = tx.send(BgEvent::LoginOk(resolved, st));
            }
        });
    }

    fn trigger_login(&mut self, creds: Credentials) {
        self.is_busy = true;
        self.status_line = if creds.is_m3u() {
            "Validando Lista M3U...".to_string()
        } else {
            "Conectando ao servidor Xtream...".to_string()
        };
        let tx = self.tx.clone();
        std::thread::spawn(move || {
            let client = xtream::build_client();
            match xtream::authenticate(&client, &creds) {
                Ok((resolved, st)) => {
                    let _ = tx.send(BgEvent::LoginOk(resolved, st));
                }
                Err(e) => {
                    let _ = tx.send(BgEvent::LoginErr(e));
                }
            }
        });
    }

    fn trigger_sync(&mut self, creds: Credentials) {
        self.is_busy = true;
        self.status_line = "Sincronizando canais, filmes e séries...".to_string();
        let tx = self.tx.clone();
        std::thread::spawn(move || {
            let client = xtream::build_client();
            match xtream::sync_full_catalog(&client, &creds) {
                Ok(cat) => {
                    save_catalog_cache(&cat);
                    let _ = tx.send(BgEvent::SyncOk(cat));
                }
                Err(e) => {
                    let _ = tx.send(BgEvent::SyncErr(e));
                }
            }
        });
    }

    fn trigger_epg(&self, creds: Credentials, stream_id: String, channel_name: String) {
        let tx = self.tx.clone();
        let family = network_family_key(&channel_name).map(|s| s.to_string());
        std::thread::spawn(move || {
            let client = xtream::build_client();
            let entries = xtream::fetch_short_epg(&client, &creds, &stream_id);
            let _ = tx.send(BgEvent::EpgLoaded(stream_id, family, entries));
        });
    }

    fn trigger_series(&mut self, creds: Credentials, series_id: String, title: String) {
        self.is_busy = true;
        self.status_line = format!("Carregando episódios de {title}...");
        let tx = self.tx.clone();
        std::thread::spawn(move || {
            let client = xtream::build_client();
            match xtream::fetch_series_episodes(&client, &creds, &series_id) {
                Ok(eps) => {
                    let _ = tx.send(BgEvent::SeriesLoaded(series_id, title, eps));
                }
                Err(e) => {
                    let _ = tx.send(BgEvent::SeriesErr(e));
                }
            }
        });
    }

    fn trigger_imdb(&mut self, title: String) {
        self.status_line = format!("Buscando \"{title}\" no IMDb...");
        let tx = self.tx.clone();
        std::thread::spawn(move || {
            let client = xtream::build_client();
            match xtream::fetch_imdb_info(&client, &title) {
                Ok(info) => {
                    let _ = tx.send(BgEvent::ImdbLoaded(info));
                }
                Err(e) => {
                    let _ = tx.send(BgEvent::ImdbErr(e));
                }
            }
        });
    }

    fn poll_events(&mut self) {
        while let Ok(qr_payload) = self.qr_rx.try_recv() {
            self.stop_qr_pairing();
            if !qr_payload.favorites.is_empty() {
                for fid in qr_payload.favorites {
                    self.config.favorites.insert(fid);
                }
                save_config(&self.config);
            }
            if let Some(creds) = qr_payload.creds {
                if !creds.is_m3u() {
                    self.input_server = creds.server.clone();
                    self.input_user = creds.username.clone();
                    self.input_pass = creds.password.clone();
                }
                self.status_line = "Conta recebida via QR Code! Conectando...".to_string();
                self.trigger_login(creds);
            } else {
                self.status_line = "Favoritos sincronizados via QR Code!".to_string();
            }
        }

        while let Ok(ev) = self.rx.try_recv() {
            match ev {
                BgEvent::LoginOk(creds, st) => {
                    let was_login = self.show_login;
                    self.account_status = Some(st);
                    self.config.creds = Some(creds.clone());
                    if !self.config.profiles.iter().any(|p| {
                        p.creds.clean_server().eq_ignore_ascii_case(&creds.clean_server())
                            && p.creds.username.eq_ignore_ascii_case(&creds.username)
                    }) {
                        let label = if creds.is_m3u() {
                            "Lista M3U".to_string()
                        } else {
                            creds.username.clone()
                        };
                        self.config.profiles.push(SavedProfile {
                            label,
                            creds: creds.clone(),
                        });
                    }
                    save_config(&self.config);
                    self.show_login = false;
                    if was_login || self.catalog.live_streams.is_empty() {
                        self.trigger_sync(creds);
                    } else {
                        self.is_busy = false;
                        self.status_line = "Conectado.".to_string();
                    }
                }
                BgEvent::LoginErr(e) => {
                    self.is_busy = false;
                    self.status_line = format!("Erro no login: {e}");
                }
                BgEvent::SyncOk(cat) => {
                    self.is_busy = false;
                    self.status_line = format!(
                        "Sincronizado: {} canais • {} filmes • {} séries",
                        cat.live_streams.len(),
                        cat.movie_streams.len(),
                        cat.series_streams.len()
                    );
                    self.catalog = cat;
                }
                BgEvent::SyncErr(e) => {
                    self.is_busy = false;
                    self.status_line = format!("Erro na sincronização: {e}");
                }
                BgEvent::EpgLoaded(id, family, entries) => {
                    if !entries.is_empty() {
                        if let Some(fam) = family {
                            self.epg_by_family.insert(fam, entries.clone());
                        }
                        self.epg_by_channel.insert(id, entries);
                    }
                }
                BgEvent::SeriesLoaded(_id, title, eps) => {
                    self.is_busy = false;
                    self.selected_season = eps.first().map(|e| e.season).unwrap_or(1);
                    self.active_series_title = Some(title);
                    self.active_series_episodes = eps;
                    self.status_line = "Episódios carregados.".to_string();
                }
                BgEvent::SeriesErr(e) => {
                    self.is_busy = false;
                    self.status_line = e;
                }
                BgEvent::ImdbLoaded(info) => {
                    self.imdb_modal = Some(info);
                    self.status_line = "Info IMDb carregada.".to_string();
                }
                BgEvent::ImdbErr(e) => {
                    self.status_line = e;
                }
                BgEvent::UpdateFound(info) => {
                    self.update_available = Some(info);
                }
                BgEvent::UpdateNone => {}
            }
        }
    }

    fn current_categories(&self) -> &[Category] {
        match self.active_tab {
            SectionTab::Live => &self.catalog.live_categories,
            SectionTab::Movies => &self.catalog.movie_categories,
            SectionTab::Series => &self.catalog.series_categories,
            SectionTab::Favorites | SectionTab::History => &[],
        }
    }

    fn filtered_items(&self) -> Vec<&StreamItem> {
        let q = normalize_search(self.search_query.trim());
        let tokens: Vec<&str> = q.split_whitespace().collect();

        let source: Vec<&StreamItem> = match self.active_tab {
            SectionTab::Live => self.catalog.live_streams.iter().collect(),
            SectionTab::Movies => self.catalog.movie_streams.iter().collect(),
            SectionTab::Series => self.catalog.series_streams.iter().collect(),
            SectionTab::Favorites => self
                .catalog
                .live_streams
                .iter()
                .chain(self.catalog.movie_streams.iter())
                .chain(self.catalog.series_streams.iter())
                .filter(|s| self.config.favorites.contains(&s.id))
                .collect(),
            SectionTab::History => {
                let mut by_id: HashMap<&str, &StreamItem> = HashMap::new();
                for s in self
                    .catalog
                    .live_streams
                    .iter()
                    .chain(self.catalog.movie_streams.iter())
                    .chain(self.catalog.series_streams.iter())
                {
                    by_id.insert(s.id.as_str(), s);
                }
                self.config
                    .recent_history
                    .iter()
                    .filter_map(|id| by_id.get(id.as_str()).copied())
                    .collect()
            }
        };

        let mut out = Vec::new();
        let mut emitted_families: HashSet<&'static str> = HashSet::new();

        for item in source {
            if self.active_tab != SectionTab::Favorites && self.active_tab != SectionTab::History {
                if self.config.hidden_categories.contains(&item.category_id)
                    && self.selected_category_id == "__ALL__"
                    && tokens.is_empty()
                {
                    continue;
                }
                if self.selected_category_id != "__ALL__"
                    && item.category_id != self.selected_category_id
                {
                    continue;
                }
            }
            if !tokens.is_empty() && !tokens.iter().all(|t| item.search_name.contains(t)) {
                continue;
            }

            if self.active_tab == SectionTab::Live && tokens.is_empty() {
                if let Some(fam) = network_family_key(&item.name) {
                    if let Some(pref_id) = self.config.preferred_affiliates.get(fam) {
                        if emitted_families.contains(fam) {
                            continue;
                        }
                        if item.id == *pref_id {
                            emitted_families.insert(fam);
                            out.push(item);
                            continue;
                        }
                        if let Some(pref_item) =
                            self.catalog.live_streams.iter().find(|c| c.id == *pref_id)
                        {
                            emitted_families.insert(fam);
                            out.push(pref_item);
                            continue;
                        }
                    }
                }
            }

            out.push(item);
        }

        out
    }

    fn record_history(&mut self, id: &str) {
        self.config.recent_history.retain(|x| x != id);
        self.config.recent_history.insert(0, id.to_string());
        self.config.recent_history.truncate(40);
        save_config(&self.config);
    }

    fn play_stream_item(&mut self, item: &StreamItem) {
        let Some(creds) = self.config.creds.clone() else {
            return;
        };
        self.record_history(&item.id);
        match item.kind {
            StreamKind::Live => {
                let url = creds.build_live_url(&item.id, self.config.prefer_hls_live);
                self.selected_live_id = Some(item.id.clone());
                self.selected_live_name = item.name.clone();
                self.trigger_epg(creds, item.id.clone(), item.name.clone());
                match self.player.play(&url, &item.name) {
                    Ok(msg) => self.status_line = msg,
                    Err(e) => self.status_line = e,
                }
            }
            StreamKind::Movie => {
                let url = creds.build_movie_url(&item.id, &item.container_ext);
                match self.player.play(&url, &item.name) {
                    Ok(msg) => self.status_line = msg,
                    Err(e) => self.status_line = e,
                }
            }
            StreamKind::Series => {
                self.trigger_series(creds, item.id.clone(), item.name.clone());
            }
        }
    }

    fn trigger_pull_from_qr_url(&mut self) {
        let raw = self.qr_pull_url.trim().to_string();
        if raw.is_empty() {
            self.qr_status = "Cole o endereço http://192.168... exibido no QR da TV/Celular.".to_string();
            return;
        }
        self.is_busy = true;
        self.qr_status = "Puxando conta do celular/TV...".to_string();
        let tx = self.qr_tx.clone();
        let err_tx = self.tx.clone();
        std::thread::spawn(move || {
            let client = xtream::build_client();
            match xtream::pull_from_android_qr(&client, &raw) {
                Ok((creds, favorites)) => {
                    let _ = tx.send(QrPayload {
                        creds: Some(creds),
                        favorites,
                    });
                }
                Err(e) => {
                    let _ = err_tx.send(BgEvent::LoginErr(e));
                }
            }
        });
    }

    fn render_qr_modal(&mut self, ctx: &egui::Context) {
        if !self.show_qr_modal {
            return;
        }
        let mut open = true;
        let mut do_pull = false;
        egui::Window::new("Login / Sincronizar via QR Code")
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .anchor(egui::Align2::CENTER_CENTER, [0.0, 0.0])
            .show(ctx, |ui| {
                ui.vertical_centered(|ui| {
                    if let Some(tex) = &self.qr_texture {
                        ui.image((tex.id(), egui::vec2(220.0, 220.0)));
                    }
                    ui.add_space(8.0);
                    ui.label(&self.qr_status);
                    ui.label("Se o celular nao conectar (Firewall do Windows), use a opcao abaixo:");
                    ui.add_space(8.0);
                    ui.separator();
                    ui.add_space(6.0);
                    ui.label("Puxar direto da TV Box / Celular (bypassa Firewall):");
                    ui.add_sized(
                        [380.0, 26.0],
                        egui::TextEdit::singleline(&mut self.qr_pull_url)
                            .hint_text("http://192.168.x.x:porta/pair?t=..."),
                    );
                    ui.add_space(6.0);
                    if ui.button("Puxar Conta Agora").clicked() {
                        do_pull = true;
                    }
                });
            });
        if do_pull {
            self.trigger_pull_from_qr_url();
        }
        if !open {
            self.stop_qr_pairing();
        }
    }

    fn render_login(&mut self, ctx: &egui::Context, p: &Palette) {
        let mut open_qr = false;
        egui::CentralPanel::default().show(ctx, |ui| {
            ui.vertical_centered(|ui| {
                ui.add_space(55.0);
                egui::Frame::none()
                    .fill(p.card)
                    .rounding(14.0)
                    .inner_margin(28.0)
                    .stroke(egui::Stroke::new(1.0, egui::Color32::from_rgb(42, 59, 92)))
                    .show(ui, |ui| {
                        ui.set_max_width(460.0);
                        ui.heading(
                            egui::RichText::new("Welington IPTV Player — Windows Portátil")
                                .color(p.text)
                                .size(22.0),
                        );
                        ui.label(
                            egui::RichText::new(format!(
                                "v{} • Rust + mpv • 100% Portátil",
                                env!("CARGO_PKG_VERSION")
                            ))
                            .color(p.muted),
                        );
                        ui.add_space(14.0);

                        if !self.show_m3u_box {
                            ui.label(egui::RichText::new("Servidor Xtream (ex: http://servidor.com)").color(p.muted));
                            ui.add_sized([410.0, 28.0], egui::TextEdit::singleline(&mut self.input_server));
                            ui.add_space(8.0);

                            ui.label(egui::RichText::new("Usuário").color(p.muted));
                            ui.add_sized([410.0, 28.0], egui::TextEdit::singleline(&mut self.input_user));
                            ui.add_space(8.0);

                            ui.horizontal(|ui| {
                                ui.label(egui::RichText::new("Senha").color(p.muted));
                                ui.checkbox(&mut self.show_password, "Mostrar senha");
                            });
                            ui.add_sized(
                                [410.0, 28.0],
                                egui::TextEdit::singleline(&mut self.input_pass).password(!self.show_password),
                            );
                            ui.add_space(14.0);

                            if ui
                                .add_enabled(
                                    !self.is_busy,
                                    egui::Button::new(
                                        egui::RichText::new(if self.is_busy {
                                            "Conectando..."
                                        } else {
                                            "Entrar e Sincronizar"
                                        })
                                        .strong(),
                                    )
                                    .min_size(egui::vec2(240.0, 36.0)),
                                )
                                .clicked()
                            {
                                let srv = self.input_server.trim().to_string();
                                let usr = self.input_user.trim().to_string();
                                let pwd = self.input_pass.trim().to_string();
                                if !srv.is_empty() && usr.is_empty() && pwd.is_empty() && srv.to_ascii_lowercase().contains("m3u") {
                                    self.trigger_login(Credentials::for_m3u(srv));
                                } else {
                                    self.trigger_login(Credentials {
                                        server: srv,
                                        username: usr,
                                        password: pwd,
                                    });
                                }
                            }
                        } else {
                            ui.label(egui::RichText::new("URL da Lista M3U / M3U8:").color(p.muted));
                            ui.add_sized([410.0, 28.0], egui::TextEdit::singleline(&mut self.input_m3u));
                            ui.add_space(12.0);
                            if ui
                                .add_enabled(
                                    !self.is_busy,
                                    egui::Button::new(egui::RichText::new("Carregar Lista M3U").strong())
                                        .min_size(egui::vec2(220.0, 36.0)),
                                )
                                .clicked()
                            {
                                let url = self.input_m3u.trim().to_string();
                                if !url.is_empty() {
                                    self.trigger_login(Credentials::for_m3u(url));
                                }
                            }
                        }

                        ui.add_space(12.0);
                        ui.horizontal(|ui| {
                            if ui.button("[QR] Entrar com QR Code").clicked() {
                                open_qr = true;
                            }
                            let toggle_lbl = if self.show_m3u_box {
                                "Usar Xtream Codes"
                            } else {
                                "[M3U] Usar Lista M3U"
                            };
                            if ui.button(toggle_lbl).clicked() {
                                self.show_m3u_box = !self.show_m3u_box;
                            }
                        });

                        if !self.config.profiles.is_empty() {
                            ui.add_space(14.0);
                            ui.label(egui::RichText::new("Perfis salvos:").color(p.muted));
                            let profiles = self.config.profiles.clone();
                            for prof in profiles {
                                if ui
                                    .button(format!("Perfil: {} ({})", prof.label, prof.creds.clean_server()))
                                    .clicked()
                                {
                                    self.input_server = prof.creds.server.clone();
                                    self.input_user = prof.creds.username.clone();
                                    self.input_pass = prof.creds.password.clone();
                                    self.trigger_login(prof.creds);
                                }
                            }
                        }

                        ui.add_space(12.0);
                        ui.label(egui::RichText::new(&self.status_line).color(p.accent));
                    });
            });
        });

        if open_qr {
            self.open_qr_pairing(ctx);
        }
        self.render_qr_modal(ctx);
    }

    fn render_series_window(&mut self, ctx: &egui::Context) {
        let Some(title) = self.active_series_title.clone() else {
            return;
        };
        let mut open = true;
        let mut play_req: Option<(String, String, String)> = None;

        egui::Window::new(format!("{title}"))
            .open(&mut open)
            .default_size([560.0, 480.0])
            .show(ctx, |ui| {
                let mut seasons: Vec<u32> = self
                    .active_series_episodes
                    .iter()
                    .map(|e| e.season)
                    .collect();
                seasons.sort_unstable();
                seasons.dedup();

                ui.horizontal_wrapped(|ui| {
                    for s in seasons {
                        if ui
                            .selectable_label(self.selected_season == s, format!("Temp. {s}"))
                            .clicked()
                        {
                            self.selected_season = s;
                        }
                    }
                });
                ui.separator();

                egui::ScrollArea::vertical().show(ui, |ui| {
                    for ep in &self.active_series_episodes {
                        if ep.season != self.selected_season {
                            continue;
                        }
                        let watched = self.config.watched_episodes.contains(&ep.id);
                        let prefix = if watched { "✔ " } else { "▶ " };
                        let label = format!("{prefix}T{:02}E{:02} — {}", ep.season, ep.episode_num, ep.title);
                        if ui.button(label.clone()).clicked() {
                            play_req = Some((
                                ep.id.clone(),
                                ep.container_ext.clone(),
                                format!("{title} • T{:02}E{:02}", ep.season, ep.episode_num),
                            ));
                        }
                    }
                });
            });

        if !open {
            self.active_series_title = None;
        }
        if let Some((ep_id, ext, full_name)) = play_req {
            self.config.watched_episodes.insert(ep_id.clone());
            save_config(&self.config);
            if let Some(creds) = self.config.creds.as_ref() {
                let url = creds.build_episode_url(&ep_id, &ext);
                match self.player.play(&url, &full_name) {
                    Ok(msg) => self.status_line = msg,
                    Err(e) => self.status_line = e,
                }
            }
        }
    }

    fn render_imdb_window(&mut self, ctx: &egui::Context) {
        let Some(info) = self.imdb_modal.clone() else {
            return;
        };
        let mut open = true;
        egui::Window::new("Info IMDb")
            .open(&mut open)
            .collapsible(false)
            .default_size([400.0, 180.0])
            .show(ctx, |ui| {
                ui.heading(format!(
                    "{} {}",
                    info.title,
                    if info.year.is_empty() {
                        String::new()
                    } else {
                        format!("({})", info.year)
                    }
                ));
                if !info.subtitle.is_empty() {
                    ui.add_space(6.0);
                    ui.label(&info.subtitle);
                }
                ui.add_space(10.0);
                ui.hyperlink_to(
                    "Abrir página completa no IMDb",
                    format!("https://www.imdb.com/title/{}/", info.imdb_id),
                );
            });
        if !open {
            self.imdb_modal = None;
        }
    }

    fn render_settings_window(&mut self, ctx: &egui::Context) {
        if !self.show_settings {
            return;
        }
        let mut open = true;
        let mut theme_changed = false;
        let mut open_qr = false;

        egui::Window::new("Configurações")
            .open(&mut open)
            .default_size([470.0, 440.0])
            .show(ctx, |ui| {
                ui.label("Tema visual:");
                ui.horizontal(|ui| {
                    for mode in [ThemeMode::Sky, ThemeMode::Amoled, ThemeMode::Cinema] {
                        if ui
                            .selectable_label(self.config.theme == mode, mode.label())
                            .clicked()
                        {
                            self.config.theme = mode;
                            theme_changed = true;
                            save_config(&self.config);
                        }
                    }
                });

                ui.add_space(10.0);
                if ui
                    .checkbox(
                        &mut self.config.prefer_hls_live,
                        "Preferir HLS (.m3u8) em canais Ao Vivo (padrão: .ts)",
                    )
                    .changed()
                {
                    save_config(&self.config);
                }

                ui.add_space(10.0);
                ui.label("Sleep Timer (desligamento automático):");
                ui.horizontal(|ui| {
                    for mins in [0u64, 15, 30, 60, 90, 120] {
                        let lbl = if mins == 0 {
                            "Desligado".to_string()
                        } else {
                            format!("{mins}m")
                        };
                        if ui.small_button(lbl).clicked() {
                            if mins == 0 {
                                self.sleep_deadline = None;
                                self.status_line = "Sleep Timer desativado.".to_string();
                            } else {
                                self.sleep_deadline = Some(Instant::now() + Duration::from_secs(mins * 60));
                                self.status_line = format!("Sleep Timer definido para {mins} minutos.");
                            }
                        }
                    }
                });

                ui.add_space(12.0);
                ui.label("Filiais preferidas fixadas:");
                if self.config.preferred_affiliates.is_empty() {
                    ui.label("Nenhuma filial fixada. Clique em [Fixar] ao lado de uma Globo/SBT/Record/Band.");
                } else {
                    let keys: Vec<String> = self.config.preferred_affiliates.keys().cloned().collect();
                    for fam in keys {
                        ui.horizontal(|ui| {
                            ui.label(format!("• {}", network_family_label(&fam)));
                            if ui.small_button("Remover filtro").clicked() {
                                self.config.preferred_affiliates.remove(&fam);
                                save_config(&self.config);
                            }
                        });
                    }
                }

                if !self.config.hidden_categories.is_empty() {
                    ui.add_space(10.0);
                    if ui
                        .button(format!(
                            "Restaurar {} categorias ocultas",
                            self.config.hidden_categories.len()
                        ))
                        .clicked()
                    {
                        self.config.hidden_categories.clear();
                        save_config(&self.config);
                    }
                }

                ui.add_space(12.0);
                ui.horizontal_wrapped(|ui| {
                    if ui.button("[QR] Parear / Sincronizar").clicked() {
                        open_qr = true;
                    }
                    if ui.button("Checar Atualização Windows").clicked() {
                        self.trigger_update_check();
                        self.status_line = "Verificando nova versão Windows no GitHub...".to_string();
                    }
                    if ui.button("Trocar Servidor / Sair").clicked() {
                        self.player.stop();
                        self.show_login = true;
                        self.show_settings = false;
                    }
                });
            });

        if theme_changed {
            self.apply_theme(ctx);
        }
        if open_qr {
            self.show_settings = false;
            self.open_qr_pairing(ctx);
        }
        if !open {
            self.show_settings = false;
        }
    }
}

impl eframe::App for IptvApp {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        self.poll_events();

        if let Some(deadline) = self.sleep_deadline {
            if Instant::now() >= deadline {
                self.player.stop();
                ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                return;
            }
            ctx.request_repaint_after(Duration::from_secs(5));
        }

        if self.is_busy || self.show_qr_modal {
            ctx.request_repaint_after(Duration::from_millis(120));
        }

        let p = palette_for(self.config.theme);

        if self.show_login {
            self.render_login(ctx, &p);
            return;
        }

        // Top Navigation Bar
        egui::TopBottomPanel::top("top_bar")
            .frame(egui::Frame::none().fill(p.panel).inner_margin(10.0))
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    ui.label(
                        egui::RichText::new("Welington IPTV")
                            .strong()
                            .size(17.0)
                            .color(p.accent),
                    );
                    ui.separator();

                    for (tab, label) in [
                        (SectionTab::Live, "Ao Vivo"),
                        (SectionTab::Movies, "Filmes"),
                        (SectionTab::Series, "Séries"),
                        (SectionTab::Favorites, "Favoritos"),
                        (SectionTab::History, "Recentes"),
                    ] {
                        if ui.selectable_label(self.active_tab == tab, label).clicked() {
                            self.active_tab = tab;
                            self.selected_category_id = "__ALL__".to_string();
                        }
                    }

                    ui.separator();
                    ui.label("Buscar:");
                    ui.add_sized(
                        [220.0, 24.0],
                        egui::TextEdit::singleline(&mut self.search_query)
                            .hint_text("Buscar canal, filme ou série..."),
                    );
                    if !self.search_query.is_empty() && ui.small_button("X").clicked() {
                        self.search_query.clear();
                    }

                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if ui.button("Config").on_hover_text("Configurações").clicked() {
                            self.show_settings = !self.show_settings;
                        }
                        if ui.button("QR Code").on_hover_text("Sincronizar com Celular via QR Code").clicked() {
                            self.open_qr_pairing(ctx);
                        }
                        if ui
                            .add_enabled(!self.is_busy, egui::Button::new("Sincronizar"))
                            .clicked()
                        {
                            if let Some(creds) = self.config.creds.clone() {
                                self.trigger_sync(creds);
                            }
                        }
                        if let Some(st) = &self.account_status {
                            ui.label(
                                egui::RichText::new(format!(
                                    "Validade: {} ({}/{})",
                                    st.exp_label, st.active_cons, st.max_cons
                                ))
                                .small()
                                .color(p.muted),
                            );
                        }
                    });
                });

                if let Some(upd) = &self.update_available {
                    ui.add_space(6.0);
                    ui.horizontal(|ui| {
                        ui.label(
                            egui::RichText::new(format!(
                                "Nova versão Windows disponível: v{}",
                                upd.version
                            ))
                            .strong()
                            .color(p.accent),
                        );
                        ui.hyperlink_to("Baixar ZIP Portátil no GitHub", &upd.download_url);
                    });
                }
            });

        // Bottom Status & Live EPG Bar
        egui::TopBottomPanel::bottom("bottom_bar")
            .frame(egui::Frame::none().fill(p.panel).inner_margin(8.0))
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    ui.label(egui::RichText::new(&self.status_line).small().color(p.muted));
                    if let Some(deadline) = self.sleep_deadline {
                        let rem = deadline.saturating_duration_since(Instant::now()).as_secs() / 60;
                        ui.separator();
                        ui.label(egui::RichText::new(format!("Sleep: {}m", rem + 1)).small().color(p.accent));
                    }
                    if let Some(live_id) = &self.selected_live_id {
                        let epg = self.epg_by_channel.get(live_id).or_else(|| {
                            network_family_key(&self.selected_live_name)
                                .and_then(|fam| self.epg_by_family.get(fam))
                        });
                        if let Some(list) = epg {
                            if let Some(now) = list.first() {
                                ui.separator();
                                ui.label(
                                    egui::RichText::new(format!(
                                        "Agora ({}-{}): {}",
                                        now.start_label, now.end_label, now.title
                                    ))
                                    .small()
                                    .color(p.accent),
                                );
                                if let Some(next) = list.get(1) {
                                    ui.label(
                                        egui::RichText::new(format!(
                                            "• A seguir ({}): {}",
                                            next.start_label, next.title
                                        ))
                                        .small()
                                        .color(p.muted),
                                    );
                                }
                            }
                        }
                    }
                });
            });

        // Left Sidebar — Categories (with right-click to hide category)
        let mut hide_cat_id: Option<String> = None;
        if self.active_tab != SectionTab::Favorites && self.active_tab != SectionTab::History {
            egui::SidePanel::left("categories_panel")
                .default_width(250.0)
                .min_width(180.0)
                .frame(egui::Frame::none().fill(p.panel).inner_margin(8.0))
                .show(ctx, |ui| {
                    ui.label(
                        egui::RichText::new("CATEGORIAS (clique direito p/ ocultar)")
                            .small()
                            .strong()
                            .color(p.muted),
                    );
                    ui.add_space(6.0);
                    egui::ScrollArea::vertical().show(ui, |ui| {
                        if ui
                            .selectable_label(self.selected_category_id == "__ALL__", "Todos")
                            .clicked()
                        {
                            self.selected_category_id = "__ALL__".to_string();
                        }
                        let cats: Vec<(String, String)> = self
                            .current_categories()
                            .iter()
                            .filter(|c| !self.config.hidden_categories.contains(&c.id))
                            .map(|c| (c.id.clone(), c.name.clone()))
                            .collect();
                        for (cid, cname) in cats {
                            let resp = ui.selectable_label(self.selected_category_id == cid, cname);
                            if resp.clicked() {
                                self.selected_category_id = cid.clone();
                            }
                            resp.context_menu(|ui| {
                                if ui.button("Ocultar categoria").clicked() {
                                    hide_cat_id = Some(cid.clone());
                                    ui.close_menu();
                                }
                            });
                        }
                    });
                });
        }
        if let Some(cid) = hide_cat_id {
            self.config.hidden_categories.insert(cid);
            if self.selected_category_id != "__ALL__"
                && self.config.hidden_categories.contains(&self.selected_category_id)
            {
                self.selected_category_id = "__ALL__".to_string();
            }
            save_config(&self.config);
        }

        // Main Panel — Virtualized Stream List
        let mut play_target: Option<StreamItem> = None;
        let mut toggle_fav_id: Option<String> = None;
        let mut pin_affiliate: Option<(String, String, String)> = None;
        let mut imdb_query: Option<String> = None;

        egui::CentralPanel::default()
            .frame(egui::Frame::none().fill(p.bg).inner_margin(10.0))
            .show(ctx, |ui| {
                let items: Vec<StreamItem> = self.filtered_items().into_iter().cloned().collect();
                ui.horizontal(|ui| {
                    ui.label(
                        egui::RichText::new(format!("{} itens exibidos", items.len()))
                            .small()
                            .color(p.muted),
                    );
                });
                ui.add_space(6.0);

                let row_height = 36.0;
                egui::ScrollArea::vertical().auto_shrink([false, false]).show_rows(
                    ui,
                    row_height,
                    items.len(),
                    |ui, row_range| {
                        for idx in row_range {
                            let item = &items[idx];
                            let is_fav = self.config.favorites.contains(&item.id);
                            let fam_opt = if item.kind == StreamKind::Live {
                                network_family_key(&item.name)
                            } else {
                                None
                            };
                            let is_pinned = fam_opt
                                .and_then(|f| self.config.preferred_affiliates.get(f))
                                .map(|id| id == &item.id)
                                .unwrap_or(false);

                            egui::Frame::none()
                                .fill(p.card)
                                .rounding(6.0)
                                .inner_margin(egui::Margin::symmetric(10.0, 5.0))
                                .show(ui, |ui| {
                                    ui.horizontal(|ui| {
                                        let play_label = match item.kind {
                                            StreamKind::Series => "Abrir",
                                            _ => "▶ Assistir",
                                        };
                                        if ui.small_button(play_label).clicked() {
                                            play_target = Some(item.clone());
                                        }

                                        let title_resp = ui.add(
                                            egui::Label::new(
                                                egui::RichText::new(&item.name)
                                                    .color(p.text)
                                                    .strong(),
                                            )
                                            .sense(egui::Sense::click()),
                                        );
                                        if title_resp.double_clicked() || title_resp.clicked() {
                                            play_target = Some(item.clone());
                                        }

                                        ui.with_layout(
                                            egui::Layout::right_to_left(egui::Align::Center),
                                            |ui| {
                                                let fav_txt = if is_fav { "★" } else { "☆" };
                                                if ui
                                                    .small_button(fav_txt)
                                                    .on_hover_text("Favoritar")
                                                    .clicked()
                                                {
                                                    toggle_fav_id = Some(item.id.clone());
                                                }

                                                if item.kind != StreamKind::Live {
                                                    if ui
                                                        .small_button("IMDb")
                                                        .on_hover_text("Ver informações no IMDb")
                                                        .clicked()
                                                    {
                                                        imdb_query = Some(item.name.clone());
                                                    }
                                                }

                                                if let Some(fam) = fam_opt {
                                                    let pin_txt = if is_pinned {
                                                        "Filial Fixa"
                                                    } else {
                                                        "Fixar Filial"
                                                    };
                                                    if ui
                                                        .small_button(pin_txt)
                                                        .on_hover_text(format!(
                                                            "Mostrar apenas esta filial da {}",
                                                            network_family_label(fam)
                                                        ))
                                                        .clicked()
                                                    {
                                                        pin_affiliate = Some((
                                                            fam.to_string(),
                                                            item.id.clone(),
                                                            item.name.clone(),
                                                        ));
                                                    }
                                                }

                                                if !item.rating.is_empty() && item.rating != "0" {
                                                    ui.label(
                                                        egui::RichText::new(format!("Nota {}", item.rating))
                                                            .small()
                                                            .color(p.muted),
                                                    );
                                                }
                                            },
                                        );
                                    });
                                });
                            ui.add_space(3.0);
                        }
                    },
                );
            });

        if let Some(item) = play_target {
            self.play_stream_item(&item);
        }
        if let Some(q) = imdb_query {
            self.trigger_imdb(q);
        }
        if let Some(fid) = toggle_fav_id {
            if !self.config.favorites.remove(&fid) {
                self.config.favorites.insert(fid);
            }
            save_config(&self.config);
        }
        if let Some((fam, id, name)) = pin_affiliate {
            if self.config.preferred_affiliates.get(&fam).map(|s| s == &id).unwrap_or(false) {
                self.config.preferred_affiliates.remove(&fam);
                self.status_line = format!("Filtro de filial removido para {}.", network_family_label(&fam));
            } else {
                self.config.preferred_affiliates.insert(fam.clone(), id);
                self.status_line = format!("Filial preferida fixada: {name}");
            }
            save_config(&self.config);
        }

        self.render_series_window(ctx);
        self.render_imdb_window(ctx);
        self.render_settings_window(ctx);
        self.render_qr_modal(ctx);
    }
}
