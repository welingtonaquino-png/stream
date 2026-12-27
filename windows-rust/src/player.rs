use std::io::Write;
use std::path::PathBuf;
use std::process::{Child, Command};

#[cfg(windows)]
use std::os::windows::process::CommandExt;

const MPV_PIPE_NAME: &str = r"\\.\pipe\welington_iptv_mpv";

pub struct MpvController {
    child: Option<Child>,
}

impl Default for MpvController {
    fn default() -> Self {
        Self { child: None }
    }
}

impl MpvController {
    fn find_mpv_binary() -> PathBuf {
        if let Ok(exe) = std::env::current_exe() {
            if let Some(dir) = exe.parent() {
                let bundled_sub = dir.join("mpv").join("mpv.exe");
                if bundled_sub.exists() {
                    return bundled_sub;
                }
                let bundled_root = dir.join("mpv.exe");
                if bundled_root.exists() {
                    return bundled_root;
                }
            }
        }
        PathBuf::from("mpv")
    }

    fn is_running(&mut self) -> bool {
        if let Some(child) = self.child.as_mut() {
            match child.try_wait() {
                Ok(None) => return true,
                _ => {
                    self.child = None;
                    return false;
                }
            }
        }
        false
    }

    fn send_ipc_command(&self, payload: &serde_json::Value) -> bool {
        let Ok(mut pipe) = std::fs::OpenOptions::new().write(true).open(MPV_PIPE_NAME) else {
            return false;
        };
        let line = format!("{}\n", payload);
        pipe.write_all(line.as_bytes()).is_ok()
    }

    /// Plays a stream inside the single portable mpv window.
    /// If mpv is already open, switches channel instantaneously via Named Pipe JSON IPC.
    pub fn play(&mut self, url: &str, title: &str) -> Result<String, String> {
        let full_title = format!("Welington IPTV Player — {title}");

        if self.is_running() {
            let cmd_load = serde_json::json!({
                "command": ["loadfile", url, "replace"]
            });
            if self.send_ipc_command(&cmd_load) {
                let _ = self.send_ipc_command(&serde_json::json!({
                    "command": ["set_property", "force-media-title", title]
                }));
                let _ = self.send_ipc_command(&serde_json::json!({
                    "command": ["set_property", "title", full_title]
                }));
                return Ok(format!("Reproduzindo: {title}"));
            }
        }

        let mpv_bin = Self::find_mpv_binary();
        let mut cmd = Command::new(&mpv_bin);
        cmd.arg(format!("--input-ipc-server={MPV_PIPE_NAME}"))
            .arg("--hwdec=auto-safe")
            .arg("--cache=yes")
            .arg("--demuxer-max-bytes=48MiB")
            .arg("--demuxer-readahead-secs=10")
            .arg("--force-window=immediate")
            .arg("--osc=yes")
            .arg("--keep-open=no")
            .arg("--slang=por,pt,pt-BR,pob")
            .arg("--alang=por,pt,pt-BR,pob")
            .arg(format!("--force-media-title={title}"))
            .arg(format!("--title={full_title}"))
            .arg(url);

        #[cfg(windows)]
        {
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            cmd.creation_flags(CREATE_NO_WINDOW);
        }

        match cmd.spawn() {
            Ok(child) => {
                self.child = Some(child);
                Ok(format!("Reproduzindo: {title}"))
            }
            Err(e) => Err(format!(
                "Não foi possível abrir o player mpv ({}). Verifique se a pasta mpv\\mpv.exe está junto do executável. Erro: {e}",
                mpv_bin.display()
            )),
        }
    }

    pub fn stop(&mut self) {
        if self.is_running() {
            let _ = self.send_ipc_command(&serde_json::json!({ "command": ["quit"] }));
        }
        if let Some(mut c) = self.child.take() {
            let _ = c.kill();
        }
    }
}

impl Drop for MpvController {
    fn drop(&mut self) {
        self.stop();
    }
}
