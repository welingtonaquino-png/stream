use crate::models::{
    normalize_search, AccountStatus, CatalogCache, Category, Credentials, EpgEntry, EpisodeItem,
    ImdbInfo, StreamItem, StreamKind, WinUpdateInfo, M3U_USER_SENTINEL,
};
use base64::Engine;
use chrono::{Local, TimeZone};
use reqwest::blocking::Client;
use reqwest::header::{HeaderMap, HeaderValue, ACCEPT};
use serde_json::Value;
use std::collections::HashMap;
use std::time::Duration;

pub fn build_client_with_ua(ua: &str) -> Client {
    let mut headers = HeaderMap::new();
    headers.insert(ACCEPT, HeaderValue::from_static("*/*"));

    Client::builder()
        .timeout(Duration::from_secs(25))
        .user_agent(ua)
        .default_headers(headers)
        .http1_only()
        .danger_accept_invalid_certs(true)
        .redirect(reqwest::redirect::Policy::limited(10))
        .build()
        .unwrap_or_else(|_| Client::new())
}

pub fn build_client() -> Client {
    build_client_with_ua("okhttp/4.12.0")
}

fn api_url_encoded(creds: &Credentials, action: Option<&str>, extra: Option<&str>, encode_creds: bool) -> String {
    let u = if encode_creds {
        urlencoding::encode(creds.username.trim()).into_owned()
    } else {
        creds.username.trim().to_string()
    };
    let p = if encode_creds {
        urlencoding::encode(creds.password.trim()).into_owned()
    } else {
        creds.password.trim().to_string()
    };
    let mut url = format!("{}/player_api.php?username={u}&password={p}", creds.clean_server());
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

fn api_url(creds: &Credentials, action: Option<&str>, extra: Option<&str>) -> String {
    api_url_encoded(creds, action, extra, true)
}

fn val_str(v: &Value, key: &str) -> String {
    match v.get(key) {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Number(n)) => n.to_string(),
        _ => String::new(),
    }
}

fn parse_xtream_auth_body(body: &str) -> Result<AccountStatus, String> {
    let root: Value = serde_json::from_str(body)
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

/// Authenticates against Xtream Codes (or M3U).
/// Automatically retries across multiple User-Agents, encoding modes, and HTTPS fallback
/// if the panel returns HTTP 400/403. Returns the working Credentials + AccountStatus.
pub fn authenticate(client: &Client, creds: &Credentials) -> Result<(Credentials, AccountStatus), String> {
    if creds.is_m3u() {
        let url = creds.clean_server();
        let resp = client
            .get(&url)
            .send()
            .map_err(|e| format!("Falha ao baixar M3U: {e}"))?;
        if !resp.status().is_success() {
            return Err(format!("Erro HTTP {} ao baixar M3U", resp.status().as_u16()));
        }
        let text = resp
            .text()
            .map_err(|e| format!("Erro lendo M3U: {e}"))?;
        if !text.to_ascii_uppercase().contains("#EXTM3U") && !text.to_ascii_uppercase().contains("#EXTINF") {
            return Err("A URL informada não parece ser uma lista M3U válida.".to_string());
        }
        return Ok((
            creds.clone(),
            AccountStatus {
                status: "M3U".to_string(),
                exp_label: "Lista M3U".to_string(),
                active_cons: "1".to_string(),
                max_cons: "1".to_string(),
            },
        ));
    }

    let mut attempts: Vec<(Credentials, &str, bool)> = vec![
        (creds.clone(), "okhttp/4.12.0", true),
        (
            creds.clone(),
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
            true,
        ),
        (creds.clone(), "IPTVSmartersPlayer", false),
        (creds.clone(), "Dalvik/2.1.0 (Linux; U; Android 12)", true),
    ];

    // If user typed http:// without an explicit port, also try https:// fallback
    let clean = creds.clean_server();
    if let Some(rest) = clean.strip_prefix("http://") {
        if !rest.contains(':') {
            let mut https_creds = creds.clone();
            https_creds.server = format!("https://{rest}");
            attempts.push((https_creds, "okhttp/4.12.0", true));
        }
    }

    let mut last_err = String::from("Falha desconhecida no login.");

    for (try_creds, ua, encode_creds) in attempts {
        let c = build_client_with_ua(ua);
        let url = api_url_encoded(&try_creds, None, None, encode_creds);
        match c.get(&url).send() {
            Ok(resp) => {
                let code = resp.status();
                let body = resp.text().unwrap_or_default();
                if code.is_success() {
                    match parse_xtream_auth_body(&body) {
                        Ok(st) => return Ok((try_creds, st)),
                        Err(e) => return Err(e),
                    }
                } else {
                    let snippet: String = body.trim().chars().take(90).collect();
                    last_err = if snippet.is_empty() {
                        format!("Servidor retornou HTTP {}", code.as_u16())
                    } else {
                        format!("Servidor retornou HTTP {} ({})", code.as_u16(), snippet)
                    };
                    // Retry next strategy only on 400 / 403 / 405 / 406
                    let num = code.as_u16();
                    if num != 400 && num != 403 && num != 405 && num != 406 {
                        return Err(last_err);
                    }
                }
            }
            Err(e) => {
                last_err = format!("Falha de conexão: {e}");
            }
        }
    }

    Err(format!(
        "{last_err} — Confira URL (com porta se houver), usuário e senha."
    ))
}

/// Pulls account + favorites directly from Android TV Box / Mobile app's QR Code URL
/// using an outbound HTTP GET (never blocked by Windows Firewall).
pub fn pull_from_android_qr(client: &Client, raw_url: &str) -> Result<(Credentials, Vec<String>), String> {
    let trimmed = raw_url.trim();
    if trimmed.is_empty() {
        return Err("Cole o endereço exibido no QR Code da TV ou do Celular.".to_string());
    }
    let export_url = if trimmed.contains("/pair?") {
        trimmed.replacen("/pair?", "/export?", 1)
    } else {
        trimmed.to_string()
    };
    let resp = client
        .get(&export_url)
        .send()
        .map_err(|e| format!("Não foi possível conectar ao celular/TV: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("Celular/TV retornou HTTP {}", resp.status().as_u16()));
    }
    let obj: Value = resp
        .json()
        .map_err(|e| format!("Resposta inválida do pareamento: {e}"))?;

    let s = |k: &str| obj.get(k).and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
    let mode = s("mode");
    let server = s("server");
    let username = s("username");
    let password = s("password");

    let mut favs = Vec::new();
    if let Some(arr) = obj
        .get("sync_data")
        .and_then(|sd| sd.get("favorites"))
        .and_then(|f| f.as_array())
    {
        for el in arr {
            if let Some(id) = el.as_str() {
                favs.push(id.to_string());
            } else if let Some(n) = el.as_i64() {
                favs.push(n.to_string());
            }
        }
    }

    let creds = if mode == "m3u" || username == M3U_USER_SENTINEL {
        if server.is_empty() {
            return Err("Nenhuma conta M3U encontrada no aparelho.".to_string());
        }
        Credentials::for_m3u(server)
    } else if !server.is_empty() && !username.is_empty() && !password.is_empty() {
        Credentials {
            server,
            username,
            password,
        }
    } else {
        return Err("Nenhuma conta encontrada no aparelho.".to_string());
    };

    Ok((creds, favs))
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

fn extract_m3u_attr(line: &str, attr: &str) -> String {
    let needle = format!("{attr}=\"");
    if let Some(start) = line.find(&needle) {
        let rest = &line[start + needle.len()..];
        if let Some(end) = rest.find('"') {
            return rest[..end].trim().to_string();
        }
    }
    String::new()
}

fn sync_m3u_catalog(client: &Client, creds: &Credentials) -> Result<CatalogCache, String> {
    let url = creds.clean_server();
    let resp = client
        .get(&url)
        .send()
        .map_err(|e| format!("Falha ao baixar M3U: {e}"))?;
    let text = resp
        .text()
        .map_err(|e| format!("Erro lendo M3U: {e}"))?;

    let mut cat_map: HashMap<String, String> = HashMap::new();
    let mut live_categories = Vec::new();
    let mut live_streams = Vec::new();
    let mut pending_name = String::new();
    let mut pending_group = String::new();
    let mut pending_logo = String::new();

    for raw_line in text.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if line.starts_with("#EXTINF") {
            pending_group = extract_m3u_attr(line, "group-title");
            if pending_group.is_empty() {
                pending_group = "Geral".to_string();
            }
            pending_logo = extract_m3u_attr(line, "tvg-logo");
            pending_name = line
                .rsplit_once(',')
                .map(|(_, r)| r.trim().to_string())
                .unwrap_or_default();
        } else if !line.starts_with('#') && (line.starts_with("http://") || line.starts_with("https://")) {
            let group = if pending_group.is_empty() {
                "Geral".to_string()
            } else {
                pending_group.clone()
            };
            let cat_id = if let Some(existing) = cat_map.get(&group) {
                existing.clone()
            } else {
                let id = format!("m3u_{}", cat_map.len() + 1);
                cat_map.insert(group.clone(), id.clone());
                live_categories.push(Category {
                    id: id.clone(),
                    name: group,
                });
                id
            };
            let name = if pending_name.is_empty() {
                format!("Canal {}", live_streams.len() + 1)
            } else {
                pending_name.clone()
            };
            let search_name = normalize_search(&name);
            live_streams.push(StreamItem {
                id: line.to_string(),
                name,
                search_name,
                category_id: cat_id,
                container_ext: String::new(),
                icon_url: pending_logo.clone(),
                rating: String::new(),
                kind: StreamKind::Live,
            });
            pending_name.clear();
            pending_group.clear();
            pending_logo.clear();
        }
    }

    if live_streams.is_empty() {
        return Err("Nenhum canal encontrado na lista M3U.".to_string());
    }

    Ok(CatalogCache {
        live_categories,
        live_streams,
        movie_categories: Vec::new(),
        movie_streams: Vec::new(),
        series_categories: Vec::new(),
        series_streams: Vec::new(),
    })
}

pub fn sync_full_catalog(client: &Client, creds: &Credentials) -> Result<CatalogCache, String> {
    if creds.is_m3u() {
        return sync_m3u_catalog(client, creds);
    }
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
    if creds.is_m3u() {
        return Vec::new();
    }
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

pub fn fetch_imdb_info(client: &Client, query: &str) -> Result<ImdbInfo, String> {
    let clean = query
        .split('(')
        .next()
        .unwrap_or(query)
        .replace("FHD", "")
        .replace("UHD", "")
        .replace("4K", "")
        .replace("HD", "")
        .trim()
        .to_string();
    if clean.is_empty() {
        return Err("Título vazio.".to_string());
    }
    let enc = urlencoding::encode(&clean);
    let url = format!("https://v3.sg.media-imdb.com/suggestion/x/{enc}.json");
    let resp = client
        .get(&url)
        .send()
        .map_err(|e| format!("Falha ao consultar IMDb: {e}"))?;
    let root: Value = resp
        .json()
        .map_err(|e| format!("Resposta IMDb inválida: {e}"))?;
    let arr = root
        .get("d")
        .and_then(|v| v.as_array())
        .ok_or_else(|| "Nenhum título encontrado no IMDb.".to_string())?;
    for item in arr {
        let id = val_str(item, "id");
        if !id.starts_with("tt") {
            continue;
        }
        let title = val_str(item, "l");
        let year = val_str(item, "y");
        let cast = val_str(item, "s");
        let kind = val_str(item, "q");
        let subtitle = if !kind.is_empty() && !cast.is_empty() {
            format!("{kind} • {cast}")
        } else if !cast.is_empty() {
            cast
        } else {
            kind
        };
        return Ok(ImdbInfo {
            title,
            year,
            subtitle,
            imdb_id: id,
        });
    }
    Err(format!("Nenhum resultado IMDb para \"{clean}\"."))
}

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
