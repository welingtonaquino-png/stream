use crate::models::{AppConfig, Credentials, M3U_USER_SENTINEL};
use eframe::egui;
use qrcode::{Color as QrColor, QrCode};
use serde_json::Value;
use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::Sender;
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

#[derive(Debug, Clone)]
pub struct QrPayload {
    pub creds: Option<Credentials>,
    pub favorites: Vec<String>,
}

pub struct QrPairingHandle {
    pub pair_url: String,
    running: Arc<AtomicBool>,
}

impl QrPairingHandle {
    pub fn stop(&self) {
        self.running.store(false, Ordering::Relaxed);
    }
}

impl Drop for QrPairingHandle {
    fn drop(&mut self) {
        self.stop();
    }
}

fn generate_token() -> String {
    let chars: &[u8] = b"abcdefghjkmnpqrstuvwxyz23456789";
    let mut seed = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(987654321);
    let mut out = String::with_capacity(10);
    for _ in 0..10 {
        seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
        let idx = ((seed >> 33) as usize) % chars.len();
        out.push(chars[idx] as char);
    }
    out
}

pub fn get_local_ipv4() -> Option<String> {
    let sock = UdpSocket::bind("0.0.0.0:0").ok()?;
    sock.connect("8.8.8.8:80").ok()?;
    let ip = sock.local_addr().ok()?.ip();
    if ip.is_ipv4() && !ip.is_loopback() {
        Some(ip.to_string())
    } else {
        None
    }
}

pub fn build_qr_color_image(content: &str) -> Option<egui::ColorImage> {
    let code = QrCode::new(content.as_bytes()).ok()?;
    let w = code.width();
    let colors = code.to_colors();
    let margin = 4usize;
    let scale = 6usize;
    let img_dim = (w + margin * 2) * scale;
    let mut pixels = vec![egui::Color32::WHITE; img_dim * img_dim];

    for y in 0..w {
        for x in 0..w {
            if colors[y * w + x] == QrColor::Dark {
                for dy in 0..scale {
                    for dx in 0..scale {
                        let px = (x + margin) * scale + dx;
                        let py = (y + margin) * scale + dy;
                        pixels[py * img_dim + px] = egui::Color32::BLACK;
                    }
                }
            }
        }
    }

    Some(egui::ColorImage {
        size: [img_dim, img_dim],
        pixels,
    })
}

pub fn start_qr_server(
    export_cfg: Option<AppConfig>,
    tx: Sender<QrPayload>,
) -> Result<QrPairingHandle, String> {
    let ip = get_local_ipv4().ok_or_else(|| {
        "Não foi possível detectar o IP local da rede Wi-Fi/Cabo.".to_string()
    })?;
    let listener = TcpListener::bind("0.0.0.0:0")
        .map_err(|e| format!("Erro ao abrir porta local para QR Code: {e}"))?;
    let port = listener
        .local_addr()
        .map_err(|e| format!("Erro obtendo porta local: {e}"))?
        .port();
    let _ = listener.set_nonblocking(true);

    let token = generate_token();
    let pair_url = format!("http://{ip}:{port}/pair?t={token}");
    let running = Arc::new(AtomicBool::new(true));
    let running_bg = Arc::clone(&running);

    std::thread::spawn(move || {
        while running_bg.load(Ordering::Relaxed) {
            match listener.accept() {
                Ok((mut stream, _)) => {
                    let _ = stream.set_read_timeout(Some(Duration::from_secs(6)));
                    handle_client(&mut stream, &token, export_cfg.as_ref(), &tx);
                }
                Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                    std::thread::sleep(Duration::from_millis(80));
                }
                Err(_) => break,
            }
        }
    });

    Ok(QrPairingHandle { pair_url, running })
}

fn handle_client(
    stream: &mut TcpStream,
    expected_token: &str,
    export_cfg: Option<&AppConfig>,
    tx: &Sender<QrPayload>,
) {
    let mut buf = Vec::with_capacity(4096);
    let mut temp = [0u8; 2048];
    let mut header_end = None;

    while buf.len() < 16384 {
        match stream.read(&mut temp) {
            Ok(0) => break,
            Ok(n) => {
                buf.extend_from_slice(&temp[..n]);
                if let Some(pos) = find_header_end(&buf) {
                    header_end = Some(pos);
                    break;
                }
            }
            Err(_) => break,
        }
    }

    let Some(h_end) = header_end else {
        return;
    };
    let header_str = String::from_utf8_lossy(&buf[..h_end]);
    let mut lines = header_str.split("\r\n");
    let req_line = lines.next().unwrap_or("");
    let mut parts = req_line.split_whitespace();
    let method = parts.next().unwrap_or("").to_ascii_uppercase();
    let path = parts.next().unwrap_or("");

    let mut content_len: usize = 0;
    let mut content_type = String::new();
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            let kl = k.trim().to_ascii_lowercase();
            if kl == "content-length" {
                content_len = v.trim().parse().unwrap_or(0);
            } else if kl == "content-type" {
                content_type = v.trim().to_ascii_lowercase();
            }
        }
    }

    if method == "GET" && path.starts_with("/export") {
        let req_tok = extract_query_param(path, "t");
        if req_tok != expected_token {
            write_http(stream, 403, "application/json", r#"{"ok":false,"error":"invalid_token"}"#);
            return;
        }
        if let Some(cfg) = export_cfg {
            if let Some(creds) = &cfg.creds {
                let favs: Vec<&String> = cfg.favorites.iter().collect();
                let payload = serde_json::json!({
                    "mode": if creds.is_m3u() { "m3u" } else { "xtream" },
                    "server": creds.clean_server(),
                    "username": creds.username,
                    "password": creds.password,
                    "sync_data": {
                        "favorites": favs
                    }
                });
                write_http(stream, 200, "application/json; charset=utf-8", &payload.to_string());
                return;
            }
        }
        write_http(stream, 404, "application/json", r#"{"ok":false,"error":"no_account"}"#);
        return;
    }

    if method == "GET" && path.starts_with("/pair") {
        write_http(stream, 200, "text/html; charset=utf-8", &build_pair_html(expected_token));
        return;
    }

    if method == "POST" && path.starts_with("/pair") {
        let max_len = content_len.min(2 * 1024 * 1024);
        let mut body_bytes = buf[h_end + 4..].to_vec();
        while body_bytes.len() < max_len {
            match stream.read(&mut temp) {
                Ok(0) => break,
                Ok(n) => body_bytes.extend_from_slice(&temp[..n]),
                Err(_) => break,
            }
        }
        body_bytes.truncate(max_len);
        let body = String::from_utf8_lossy(&body_bytes).to_string();

        let Some((req_tok, payload)) = parse_pair_payload(&body, &content_type) else {
            write_http(stream, 400, "application/json", r#"{"ok":false,"error":"invalid_payload"}"#);
            return;
        };
        if req_tok != expected_token {
            write_http(stream, 403, "application/json", r#"{"ok":false,"error":"invalid_token"}"#);
            return;
        }

        if content_type.contains("application/x-www-form-urlencoded") {
            write_http(
                stream,
                200,
                "text/html; charset=utf-8",
                "<html><body style='background:#0d1321;color:#fff;font-family:sans-serif;text-align:center;padding:40px'><h2>Dados enviados para o PC!</h2><p>Pode fechar esta página.</p></body></html>",
            );
        } else {
            write_http(stream, 200, "application/json", r#"{"ok":true}"#);
        }
        let _ = tx.send(payload);
        return;
    }

    write_http(stream, 404, "text/plain", "Not Found");
}

fn find_header_end(buf: &[u8]) -> Option<usize> {
    buf.windows(4).position(|w| w == b"\r\n\r\n")
}

fn extract_query_param(path: &str, key: &str) -> String {
    let Some((_, q)) = path.split_once('?') else {
        return String::new();
    };
    for pair in q.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k == key {
                return urlencoding::decode(v).map(|c| c.into_owned()).unwrap_or_else(|_| v.to_string());
            }
        }
    }
    String::new()
}

fn parse_pair_payload(body: &str, content_type: &str) -> Option<(String, QrPayload)> {
    let req_token: String;
    let mode: String;
    let server: String;
    let username: String;
    let password: String;
    let mut favorites = Vec::new();

    if content_type.contains("application/x-www-form-urlencoded") || !body.trim_start().starts_with('{') {
        let mut map = HashMap::new();
        for pair in body.split('&') {
            if let Some((k, v)) = pair.split_once('=') {
                let dk = urlencoding::decode(&k.replace('+', " ")).map(|c| c.into_owned()).unwrap_or_else(|_| k.to_string());
                let dv = urlencoding::decode(&v.replace('+', " ")).map(|c| c.into_owned()).unwrap_or_else(|_| v.to_string());
                map.insert(dk, dv);
            }
        }
        req_token = map.get("token").cloned().unwrap_or_default().trim().to_string();
        mode = map.get("mode").cloned().unwrap_or_else(|| "xtream".to_string()).trim().to_string();
        server = map.get("server").cloned().unwrap_or_default().trim().to_string();
        username = map.get("username").cloned().unwrap_or_default().trim().to_string();
        password = map.get("password").cloned().unwrap_or_default().trim().to_string();
    } else {
        let obj: Value = serde_json::from_str(body).ok()?;
        let s = |k: &str| obj.get(k).and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
        req_token = s("token");
        let m = s("mode");
        mode = if m.is_empty() { "xtream".to_string() } else { m };
        server = s("server");
        username = s("username");
        password = s("password");

        if let Some(arr) = obj
            .get("sync_data")
            .and_then(|sd| sd.get("favorites"))
            .and_then(|f| f.as_array())
        {
            for el in arr {
                if let Some(id) = el.as_str() {
                    favorites.push(id.to_string());
                } else if let Some(n) = el.as_i64() {
                    favorites.push(n.to_string());
                }
            }
        }
    }

    let creds = if mode == "sync_only" {
        None
    } else if mode == "m3u" || username == M3U_USER_SENTINEL {
        if server.is_empty() {
            None
        } else {
            Some(Credentials::for_m3u(server))
        }
    } else if !server.is_empty() && !username.is_empty() && !password.is_empty() {
        Some(Credentials {
            server,
            username,
            password,
        })
    } else {
        None
    };

    if creds.is_none() && favorites.is_empty() {
        return None;
    }

    Some((req_token, QrPayload { creds, favorites }))
}

fn write_http(stream: &mut TcpStream, code: u16, content_type: &str, body: &str) {
    let status = match code {
        200 => "OK",
        400 => "Bad Request",
        403 => "Forbidden",
        _ => "Not Found",
    };
    let resp = format!(
        "HTTP/1.1 {code} {status}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    let _ = stream.write_all(resp.as_bytes());
    let _ = stream.flush();
}

fn build_pair_html(token: &str) -> String {
    format!(
        r#"<!DOCTYPE html>
<html lang="pt-BR">
<head>
  <meta charset="utf-8"/>
  <meta name="viewport" content="width=device-width,initial-scale=1"/>
  <title>Welington IPTV — Conectar PC</title>
  <style>
    body{{background:#0d1321;color:#f1f5f9;font-family:sans-serif;padding:24px;max-width:420px;margin:auto}}
    h2{{color:#38bdf8;margin-bottom:6px}}
    h3{{color:#cbd5e1;margin-top:24px;font-size:15px}}
    p{{color:#94a3b8;font-size:13px}}
    input,button{{width:100%;box-sizing:border-box;padding:12px;margin-top:10px;border-radius:8px;border:1px solid #334155;font-size:15px}}
    input{{background:#1e293b;color:#fff}}
    button{{background:#0284c7;color:#fff;font-weight:bold;border:none;margin-top:14px}}
  </style>
</head>
<body>
  <h2>Welington IPTV Player (PC)</h2>
  <p>Envie sua conta Xtream Codes ou Lista M3U direto para o computador:</p>
  <h3>1. Conta Xtream Codes</h3>
  <form method="POST" action="/pair">
    <input type="hidden" name="token" value="{token}"/>
    <input type="hidden" name="mode" value="xtream"/>
    <input name="server" placeholder="URL do servidor (ex: http://servidor.com)" required/>
    <input name="username" placeholder="Usuário" required/>
    <input name="password" type="password" placeholder="Senha" required/>
    <button type="submit">Enviar Xtream para o PC</button>
  </form>
  <h3>2. Lista M3U / M3U8</h3>
  <form method="POST" action="/pair">
    <input type="hidden" name="token" value="{token}"/>
    <input type="hidden" name="mode" value="m3u"/>
    <input name="server" placeholder="URL completa da lista .m3u ou .m3u8" required/>
    <button type="submit">Enviar Lista M3U para o PC</button>
  </form>
</body>
</html>"#
    )
}
