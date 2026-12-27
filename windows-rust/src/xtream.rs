use crate::models::{
    normalize_search, AccountStatus, CatalogCache, Category, Credentials, EpgEntry, EpisodeItem,
    StreamItem, StreamKind, WinUpdateInfo,
};
use base64::Engine;
use chrono::{Local, TimeZone};
use reqwest::blocking::Client;
use serde_json::Value;
use std::time::Duration;

pub fn build_client() -> Client {
    Client::builder()
        .timeout(Duration::from_secs(25))
        .user_agent("WelingtonIPTV-Win/1.0")
        .build()
        .unwrap_or_else(|_| Client::new())
}

fn api_url(creds: &Credentials, action: Option<&str>, extra: Option<&str>) -> String {
    let mut url = format!(
        "{}/player_api.php?username={}&password={}",
        creds.clean_server(),
        urlencoding::encode(creds.username.trim()),
        urlencoding::encode(creds.password.trim())
    );
    if let Some(act) = action {
        url.push_str("&action=");
        url.push_str(act);
    }
    if let Some(ex) = extra {
        url.push('&');
        url.push_str(ex);
    }
    url
}

fn val_str(v: &Value, key: &str) -> String {
    match v.get(key) {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Number(n)) => n.to_string(),
        _ => String::new(),
    }
}

pub fn authenticate(client: &Client, creds: &Credentials) -> Result<AccountStatus, String> {
    let url = api_url(creds, None, None);
    let resp = client
        .get(&url)
        .send()
        .map_err(|e| format!("Falha de conexão: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("Servidor retornou HTTP {}", resp.status().as_u16()));
    }
    let root: Value = resp
        .json()
        .map_err(|e| format!("Resposta inválida do servidor: {e}"))?;

    let user_info = root
        .get("user_info")
        .ok_or_else(|| "Credenciais inválidas (user_info ausente)".to_string())?;

    let auth = user_info.get("auth").and_then(|v| v.as_i64()).unwrap_or(0);
    if auth != 1 {
        return Err("Usuário ou senha recusados pelo servidor Xtream.".to_string());
    }

    let status = val_str(user_info, "status");
    let active_cons = val_str(user_info, "active_cons");
    let max_cons = val_str(user_info, "max_connections");

    let exp_raw = val_str(user_info, "exp_date");
    let exp_label = if let Ok(ts) = exp_raw.parse::<i64>() {
        if let Some(dt) = Local.timestamp_opt(ts, 0).single() {
            dt.format("%d/%m/%Y").to_string()
        } else {
            "Ilimitado".to_string()
        }
    } else if exp_raw.is_empty() || exp_raw == "null" {
        "Ilimitado".to_string()
    } else {
        exp_raw
    };

    Ok(AccountStatus {
        status: if status.is_empty() { "Active".to_string() } else { status },
        exp_label,
        active_cons: if active_cons.is_empty() { "0".to_string() } else { active_cons },
        max_cons: if max_cons.is_empty() { "1".to_string() } else { max_cons },
    })
}

fn fetch_categories(client: &Client, creds: &Credentials, action: &str) -> Vec<Category> {
    let url = api_url(creds, Some(action), None);
    let Ok(resp) = client.get(&url).send() else {
        return Vec::new();
    };
    let Ok(Value::Array(arr)) = resp.json::<Value>() else {
        return Vec::new();
    };
    arr.into_iter()
        .filter_map(|v| {
            let id = val_str(&v, "category_id");
            let name = val_str(&v, "category_name");
            if id.is_empty() || name.is_empty() {
                None
            } else {
                Some(Category { id, name })
            }
        })
        .collect()
}

fn fetch_streams(client: &Client, creds: &Credentials, action: &str, kind: StreamKind) -> Vec<StreamItem> {
    let url = api_url(creds, Some(action), None);
    let Ok(resp) = client.get(&url).send() else {
        return Vec::new();
    };
    let Ok(Value::Array(arr)) = resp.json::<Value>() else {
        return Vec::new();
    };
    arr.into_iter()
        .filter_map(|v| {
            let id = match kind {
                StreamKind::Series => val_str(&v, "series_id"),
                _ => val_str(&v, "stream_id"),
            };
            let name = val_str(&v, "name");
            if id.is_empty() || name.is_empty() {
                return None;
            }
            let category_id = val_str(&v, "category_id");
            let container_ext = val_str(&v, "container_extension");
            let icon_url = match kind {
                StreamKind::Series => val_str(&v, "cover"),
                _ => val_str(&v, "stream_icon"),
            };
            let rating = val_str(&v, "rating");
            let search_name = normalize_search(&name);
            Some(StreamItem {
                id,
                name,
                search_name,
                category_id,
                container_ext,
                icon_url,
                rating,
                kind,
            })
        })
        .collect()
}

pub fn sync_full_catalog(client: &Client, creds: &Credentials) -> Result<CatalogCache, String> {
    let live_categories = fetch_categories(client, creds, "get_live_categories");
    let live_streams = fetch_streams(client, creds, "get_live_streams", StreamKind::Live);
    let movie_categories = fetch_categories(client, creds, "get_vod_categories");
    let movie_streams = fetch_streams(client, creds, "get_vod_streams", StreamKind::Movie);
    let series_categories = fetch_categories(client, creds, "get_series_categories");
    let series_streams = fetch_streams(client, creds, "get_series", StreamKind::Series);

    if live_streams.is_empty() && movie_streams.is_empty() && series_streams.is_empty() {
        return Err("Nenhum conteúdo retornado pelo servidor. Verifique a conexão e credenciais.".to_string());
    }

    Ok(CatalogCache {
        live_categories,
        live_streams,
        movie_categories,
        movie_streams,
        series_categories,
        series_streams,
    })
}

pub fn fetch_series_episodes(
    client: &Client,
    creds: &Credentials,
    series_id: &str,
) -> Result<Vec<EpisodeItem>, String> {
    let extra = format!("series_id={series_id}");
    let url = api_url(creds, Some("get_series_info"), Some(&extra));
    let resp = client
        .get(&url)
        .send()
        .map_err(|e| format!("Erro ao carregar série: {e}"))?;
    let root: Value = resp
        .json()
        .map_err(|e| format!("JSON inválido da série: {e}"))?;

    let mut episodes = Vec::new();
    if let Some(ep_map) = root.get("episodes").and_then(|v| v.as_object()) {
        for (season_key, list_val) in ep_map {
            let season_num = season_key.parse::<u32>().unwrap_or(1);
            if let Some(arr) = list_val.as_array() {
                for ep in arr {
                    let id = val_str(ep, "id");
                    if id.is_empty() {
                        continue;
                    }
                    let title = val_str(ep, "title");
                    let ep_num = val_str(ep, "episode_num").parse::<u32>().unwrap_or(0);
                    let ext = val_str(ep, "container_extension");
                    episodes.push(EpisodeItem {
                        id,
                        season: season_num,
                        episode_num: ep_num,
                        title: if title.is_empty() {
                            format!("Episódio {ep_num}")
                        } else {
                            title
                        },
                        container_ext: ext,
                    });
                }
            }
        }
    }
    episodes.sort_by_key(|e| (e.season, e.episode_num));
    Ok(episodes)
}

fn decode_b64_or_plain(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    if let Ok(bytes) = base64::engine::general_purpose::STANDARD.decode(trimmed) {
        if let Ok(text) = String::from_utf8(bytes) {
            if !text.trim().is_empty() {
                return text.trim().to_string();
            }
        }
    }
    trimmed.to_string()
}

pub fn fetch_short_epg(client: &Client, creds: &Credentials, stream_id: &str) -> Vec<EpgEntry> {
    let extra = format!("stream_id={stream_id}&limit=4");
    let url = api_url(creds, Some("get_short_epg"), Some(&extra));
    let Ok(resp) = client.get(&url).send() else {
        return Vec::new();
    };
    let Ok(root) = resp.json::<Value>() else {
        return Vec::new();
    };
    let Some(arr) = root.get("epg_listings").and_then(|v| v.as_array()) else {
        return Vec::new();
    };

    arr.iter()
        .filter_map(|v| {
            let title = decode_b64_or_plain(&val_str(v, "title"));
            if title.is_empty() {
                return None;
            }
            let description = decode_b64_or_plain(&val_str(v, "description"));
            let start_label = format_epg_time(&val_str(v, "start_timestamp"), &val_str(v, "start"));
            let end_label = format_epg_time(&val_str(v, "stop_timestamp"), &val_str(v, "end"));
            Some(EpgEntry {
                title,
                start_label,
                end_label,
                description,
            })
        })
        .collect()
}

fn format_epg_time(ts_str: &str, fallback_str: &str) -> String {
    if let Ok(ts) = ts_str.parse::<i64>() {
        if let Some(dt) = Local.timestamp_opt(ts, 0).single() {
            return dt.format("%H:%M").to_string();
        }
    }
    if fallback_str.len() >= 16 {
        return fallback_str[11..16].to_string();
    }
    String::new()
}

/// Checks GitHub Releases for the latest `win-v*` release (ignoring Android `v*` releases).
pub fn check_windows_update(client: &Client, repo: &str, current_ver: &str) -> Result<Option<WinUpdateInfo>, String> {
    if repo.trim().is_empty() || !repo.contains('/') {
        return Ok(None);
    }
    let url = format!("https://api.github.com/repos/{}/releases?per_page=15", repo.trim());
    let resp = client
        .get(&url)
        .header("Accept", "application/vnd.github+json")
        .send()
        .map_err(|e| format!("Sem acesso ao GitHub: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("GitHub retornou HTTP {}", resp.status().as_u16()));
    }
    let arr: Vec<Value> = resp
        .json()
        .map_err(|e| format!("Erro lendo releases: {e}"))?;

    for rel in arr {
        let tag = val_str(&rel, "tag_name");
        if !tag.starts_with("win-v") {
            continue;
        }
        let remote_ver = tag.trim_start_matches("win-v").trim().to_string();
        if !is_newer_version(&remote_ver, current_ver) {
            return Ok(None);
        }
        let notes = val_str(&rel, "body");
        let mut download_url = val_str(&rel, "html_url");
        if let Some(assets) = rel.get("assets").and_then(|a| a.as_array()) {
            for asset in assets {
                let name = val_str(asset, "name").to_ascii_lowercase();
                if name.ends_with(".zip") {
                    let dl = val_str(asset, "browser_download_url");
                    if !dl.is_empty() {
                        download_url = dl;
                        break;
                    }
                }
            }
        }
        return Ok(Some(WinUpdateInfo {
            version: remote_ver,
            download_url,
            notes,
        }));
    }
    Ok(None)
}

fn is_newer_version(remote: &str, current: &str) -> bool {
    let r: Vec<u32> = remote.split('.').map(|s| s.parse().unwrap_or(0)).collect();
    let c: Vec<u32> = current.split('.').map(|s| s.parse().unwrap_or(0)).collect();
    let len = r.len().max(c.len());
    for i in 0..len {
        let rv = *r.get(i).unwrap_or(&0);
        let cv = *c.get(i).unwrap_or(&0);
        if rv > cv {
            return true;
        }
        if rv < cv {
            return false;
        }
    }
    false
}
