use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;

pub const M3U_USER_SENTINEL: &str = "__M3U__";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ThemeMode {
    Sky,
    Amoled,
    Cinema,
}

impl Default for ThemeMode {
    fn default() -> Self {
        ThemeMode::Sky
    }
}

impl ThemeMode {
    pub fn label(self) -> &'static str {
        match self {
            ThemeMode::Sky => "Azul SKY",
            ThemeMode::Amoled => "AMOLED Preto Puro",
            ThemeMode::Cinema => "Cinema Vermelho",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SectionTab {
    Live,
    Movies,
    Series,
    Favorites,
    History,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Credentials {
    pub server: String,
    pub username: String,
    pub password: String,
}

impl Credentials {
    pub fn for_m3u(url: String) -> Self {
        Self {
            server: url.trim().to_string(),
            username: M3U_USER_SENTINEL.to_string(),
            password: String::new(),
        }
    }

    pub fn is_m3u(&self) -> bool {
        self.username == M3U_USER_SENTINEL
    }

    pub fn clean_server(&self) -> String {
        let trimmed = self.server.trim();
        if self.is_m3u() {
            if !trimmed.is_empty() && !trimmed.starts_with("http://") && !trimmed.starts_with("https://") {
                return format!("http://{trimmed}");
            }
            return trimmed.to_string();
        }
        let mut s = trimmed.trim_end_matches('/').to_string();
        if !s.is_empty() && !s.starts_with("http://") && !s.starts_with("https://") {
            s = format!("http://{s}");
        }
        s
    }

    pub fn build_live_url(&self, stream_id: &str, prefer_hls: bool) -> String {
        if stream_id.starts_with("http://") || stream_id.starts_with("https://") {
            return stream_id.to_string();
        }
        let ext = if prefer_hls { "m3u8" } else { "ts" };
        format!(
            "{}/live/{}/{}/{}.{}",
            self.clean_server(),
            self.username.trim(),
            self.password.trim(),
            stream_id,
            ext
        )
    }

    pub fn build_movie_url(&self, stream_id: &str, ext: &str) -> String {
        if stream_id.starts_with("http://") || stream_id.starts_with("https://") {
            return stream_id.to_string();
        }
        let clean_ext = if ext.trim().is_empty() { "mp4" } else { ext.trim() };
        format!(
            "{}/movie/{}/{}/{}.{}",
            self.clean_server(),
            self.username.trim(),
            self.password.trim(),
            stream_id,
            clean_ext
        )
    }

    pub fn build_episode_url(&self, episode_id: &str, ext: &str) -> String {
        let clean_ext = if ext.trim().is_empty() { "mp4" } else { ext.trim() };
        format!(
            "{}/series/{}/{}/{}.{}",
            self.clean_server(),
            self.username.trim(),
            self.password.trim(),
            episode_id,
            clean_ext
        )
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SavedProfile {
    pub label: String,
    pub creds: Credentials,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppConfig {
    pub creds: Option<Credentials>,
    #[serde(default)]
    pub profiles: Vec<SavedProfile>,
    #[serde(default)]
    pub theme: ThemeMode,
    #[serde(default)]
    pub prefer_hls_live: bool,
    #[serde(default)]
    pub favorites: HashSet<String>,
    #[serde(default)]
    pub hidden_categories: HashSet<String>,
    #[serde(default)]
    pub watched_episodes: HashSet<String>,
    #[serde(default)]
    pub recent_history: Vec<String>,
    /// Network family key (e.g. "globo", "sbt") -> preferred channel stream_id
    #[serde(default)]
    pub preferred_affiliates: HashMap<String, String>,
    #[serde(default = "default_repo")]
    pub update_repo: String,
}

fn default_repo() -> String {
    "welingtonaquino-png/stream".to_string()
}

impl Default for AppConfig {
    fn default() -> Self {
        Self {
            creds: None,
            profiles: Vec::new(),
            theme: ThemeMode::Sky,
            prefer_hls_live: false,
            favorites: HashSet::new(),
            hidden_categories: HashSet::new(),
            watched_episodes: HashSet::new(),
            recent_history: Vec::new(),
            preferred_affiliates: HashMap::new(),
            update_repo: default_repo(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Category {
    pub id: String,
    pub name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StreamItem {
    pub id: String,
    pub name: String,
    pub search_name: String,
    pub category_id: String,
    pub container_ext: String,
    pub icon_url: String,
    pub rating: String,
    pub kind: StreamKind,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum StreamKind {
    Live,
    Movie,
    Series,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct CatalogCache {
    pub live_categories: Vec<Category>,
    pub live_streams: Vec<StreamItem>,
    pub movie_categories: Vec<Category>,
    pub movie_streams: Vec<StreamItem>,
    pub series_categories: Vec<Category>,
    pub series_streams: Vec<StreamItem>,
}

#[derive(Debug, Clone)]
pub struct AccountStatus {
    pub status: String,
    pub exp_label: String,
    pub active_cons: String,
    pub max_cons: String,
}

#[derive(Debug, Clone)]
pub struct EpgEntry {
    pub title: String,
    pub start_label: String,
    pub end_label: String,
    pub description: String,
}

#[derive(Debug, Clone)]
pub struct EpisodeItem {
    pub id: String,
    pub season: u32,
    pub episode_num: u32,
    pub title: String,
    pub container_ext: String,
}

#[derive(Debug, Clone)]
pub struct ImdbInfo {
    pub title: String,
    pub year: String,
    pub subtitle: String,
    pub imdb_id: String,
}

#[derive(Debug, Clone)]
pub struct WinUpdateInfo {
    pub version: String,
    pub download_url: String,
    pub notes: String,
}

/// Portable `data/` directory placed directly beside WelingtonIPTV.exe.
pub fn portable_data_dir() -> PathBuf {
    let base = std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(|d| d.to_path_buf()))
        .unwrap_or_else(|| PathBuf::from("."));
    let data = base.join("data");
    let _ = std::fs::create_dir_all(&data);
    data
}

pub fn load_config() -> AppConfig {
    let path = portable_data_dir().join("config.json");
    std::fs::read_to_string(path)
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

pub fn save_config(cfg: &AppConfig) {
    let path = portable_data_dir().join("config.json");
    if let Ok(json) = serde_json::to_string_pretty(cfg) {
        let _ = std::fs::write(path, json);
    }
}

pub fn load_catalog_cache() -> CatalogCache {
    let path = portable_data_dir().join("catalog_cache.json");
    std::fs::read_to_string(path)
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

pub fn save_catalog_cache(cache: &CatalogCache) {
    let path = portable_data_dir().join("catalog_cache.json");
    if let Ok(json) = serde_json::to_string(cache) {
        let _ = std::fs::write(path, json);
    }
}

/// Accent-insensitive lowercase normalization for fast PT-BR search.
pub fn normalize_search(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for ch in input.chars() {
        let c = match ch {
            'á' | 'à' | 'ã' | 'â' | 'ä' | 'Á' | 'À' | 'Ã' | 'Â' | 'Ä' => 'a',
            'é' | 'è' | 'ê' | 'ë' | 'É' | 'È' | 'Ê' | 'Ë' => 'e',
            'í' | 'ì' | 'î' | 'ï' | 'Í' | 'Ì' | 'Î' | 'Ï' => 'i',
            'ó' | 'ò' | 'õ' | 'ô' | 'ö' | 'Ó' | 'Ò' | 'Õ' | 'Ô' | 'Ö' => 'o',
            'ú' | 'ù' | 'û' | 'ü' | 'Ú' | 'Ù' | 'Û' | 'Ü' => 'u',
            'ç' | 'Ç' => 'c',
            'ñ' | 'Ñ' => 'n',
            other => other.to_ascii_lowercase(),
        };
        out.push(c);
    }
    out
}

/// Detects major Brazilian broadcast network families for single-affiliate filtering & EPG sharing.
pub fn network_family_key(channel_name: &str) -> Option<&'static str> {
    let n = normalize_search(channel_name);
    if n.contains("globo") && !n.contains("globonews") && !n.contains("globo news") && !n.contains("globoplay") {
        return Some("globo");
    }
    if n.contains("sbt") {
        return Some("sbt");
    }
    if n.contains("record") && !n.contains("record news") && !n.contains("recordnews") {
        return Some("record");
    }
    if (n.contains("band") || n.contains("bandeirantes"))
        && !n.contains("bandnews")
        && !n.contains("band news")
        && !n.contains("bandsports")
        && !n.contains("band sports")
    {
        return Some("band");
    }
    if n.contains("redetv") || n.contains("rede tv") {
        return Some("redetv");
    }
    if n.contains("tv cultura") || n.starts_with("cultura") {
        return Some("cultura");
    }
    None
}

pub fn network_family_label(key: &str) -> &'static str {
    match key {
        "globo" => "Globo",
        "sbt" => "SBT",
        "record" => "Record",
        "band" => "Band",
        "redetv" => "RedeTV!",
        "cultura" => "TV Cultura",
        _ => "Rede",
    }
}
