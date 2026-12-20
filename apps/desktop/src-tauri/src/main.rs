#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]
use serde_json::{json, Value};
use std::{
    fs,
    path::{Path, PathBuf},
    sync::Mutex,
};
use tauri::{Manager, State};
use tauri_plugin_notification::NotificationExt;
mod cache;
mod files;
mod realtime;

type R<T> = Result<T, String>;
fn err(e: impl std::fmt::Display) -> String {
    e.to_string()
}
fn protect(bytes: &[u8], seal: bool) -> R<Vec<u8>> {
    use std::ptr::{null, null_mut};
    use windows_sys::Win32::{Foundation::LocalFree, Security::Cryptography::*};
    let input = CRYPT_INTEGER_BLOB {
        cbData: bytes.len() as u32,
        pbData: bytes.as_ptr() as *mut u8,
    };
    let mut output = CRYPT_INTEGER_BLOB::default();
    // Windows allocates the output for both DPAPI calls. Copy it before LocalFree.
    unsafe {
        let ok = if seal {
            CryptProtectData(&input, null(), null(), null(), null(), 1, &mut output)
        } else {
            CryptUnprotectData(&input, null_mut(), null(), null(), null(), 1, &mut output)
        };
        if ok == 0 {
            return Err("Windows 凭据保护失败".into());
        }
        let data = std::slice::from_raw_parts(output.pbData, output.cbData as usize).to_vec();
        LocalFree(output.pbData.cast());
        Ok(data)
    }
}
/// Replaces `to` with `from`. Plain rename fails with ERROR_NOT_SAME_DEVICE (os error 17) when
/// AppData is virtualized (packaged parent process); MOVEFILE_COPY_ALLOWED covers that case.
pub(crate) fn replace(from: &Path, to: &Path) -> R<()> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::Storage::FileSystem::*;
    let wide = |p: &Path| p.as_os_str().encode_wide().chain([0]).collect::<Vec<u16>>();
    let (a, b) = (wide(from), wide(to));
    let flags = MOVEFILE_REPLACE_EXISTING | MOVEFILE_COPY_ALLOWED | MOVEFILE_WRITE_THROUGH;
    if unsafe { MoveFileExW(a.as_ptr(), b.as_ptr(), flags) } == 0 {
        let e = std::io::Error::last_os_error();
        let _ = fs::remove_file(from);
        return Err(e.to_string());
    }
    Ok(())
}
struct App {
    root: PathBuf,
    base: String,
    http: reqwest::Client,
    session: Mutex<Value>,
    auth: tokio::sync::Mutex<()>,
    /// V0.14 QR sign-in ticket: (code, secret). The secret never reaches the WebView.
    qr: Mutex<Option<(String, String)>>,
}
impl App {
    fn account(&self) -> R<String> {
        self.session.lock().unwrap()["user"]["id"]
            .as_str()
            .map(str::to_owned)
            .ok_or("请登录".into())
    }
    fn check(&self, a: &str) -> R<()> {
        if self.account()? != a {
            return Err("账号已切换".into());
        }
        Ok(())
    }
    fn db(&self, a: &str) -> R<rusqlite::Connection> {
        self.check(a)?;
        cache::open(&self.root, a)
    }
    fn persist(&self, v: Value) -> R<()> {
        let file = self.root.join("session.bin");
        if v.is_null() {
            if file.exists() {
                fs::remove_file(file).map_err(err)?;
            }
        } else {
            let tmp = file.with_extension("tmp");
            fs::write(&tmp, protect(&serde_json::to_vec(&v).map_err(err)?, true)?).map_err(err)?;
            replace(&tmp, &file)?;
        }
        *self.session.lock().unwrap() = v;
        Ok(())
    }
    async fn grant(&self, form: Option<Value>) -> R<Value> {
        let old = self.session.lock().unwrap().clone();
        let req = if let Some(v) = form {
            self.http.post(format!("{}/auth/login", self.base)).json(&v)
        } else {
            self.http
                .post(format!("{}/auth/refresh", self.base))
                .header("Cookie", old["cookie"].as_str().ok_or("请登录")?)
        };
        let res = req
            .header("X-StarHub-Client", "web")
            .send()
            .await
            .map_err(|_| "无法连接服务器")?;
        if res.status() == 401 && form_is_refresh(res.url().path()) {
            self.persist(Value::Null)?;
        }
        let cookie = refresh_cookie(&res);
        let mut v = data(res).await?;
        v["cookie"] = json!(cookie.ok_or("未收到会话凭据")?);
        let profile = v["user"].clone();
        self.persist(v)?;
        Ok(profile)
    }
    async fn request(
        &self,
        account: &str,
        method: &str,
        path: &str,
        body: Option<Vec<u8>>,
    ) -> R<reqwest::Response> {
        for turn in 0..2 {
            let session = self.session.lock().unwrap().clone();
            if session["user"]["id"] != account {
                return Err("登录已失效，请重新登录".into());
            }
            let token = session["accessToken"].as_str().ok_or("登录已失效")?;
            let mut req = self
                .http
                .request(
                    method.parse().map_err(err)?,
                    format!("{}{}", self.base, path),
                )
                .bearer_auth(token)
                .header("X-StarHub-Client", "web");
            if let Some(bytes) = &body {
                req = req
                    .header(
                        "Content-Type",
                        // File parts are raw bytes; V0.24 account calls send JSON with PUT too.
                        if method == "PUT" && path.starts_with("/im/") {
                            "application/octet-stream"
                        } else {
                            "application/json"
                        },
                    )
                    .body(bytes.clone())
            }
            let res = req.send().await.map_err(|_| "无法连接服务器")?;
            self.check(account)?;
            if res.status() != 401 || turn == 1 {
                return Ok(res);
            }
            let _guard = self.auth.lock().await;
            self.check(account)?;
            let stale = self.session.lock().unwrap()["accessToken"] == token;
            if stale {
                self.grant(None).await?;
            }
        }
        Err("会话过期".into())
    }
}
fn refresh_cookie(res: &reqwest::Response) -> Option<String> {
    res.headers()
        .get_all("set-cookie")
        .iter()
        .filter_map(|v| v.to_str().ok())
        .find(|v| v.starts_with("sh_refresh="))
        .map(|v| v.split(';').next().unwrap().to_string())
}
fn form_is_refresh(path: &str) -> bool {
    path.ends_with("/refresh")
}
async fn data(res: reqwest::Response) -> R<Value> {
    let status = res.status();
    let mut v = res
        .json::<Value>()
        .await
        .map_err(|_| format!("服务异常 {status}"))?;
    if !status.is_success() {
        return Err(v["message"].as_str().unwrap_or("请求失败").into());
    }
    Ok(v["data"].take())
}
#[tauri::command]
async fn login(s: State<'_, App>, username: String, password: String, campus_id: u64) -> R<Value> {
    let _guard = s.auth.lock().await;
    s.grant(Some(json!({"username":username,"password":password,"campusId":campus_id,"device":"Windows · 星集桌面"}))).await
}
/// V0.14: asks Core for a QR ticket. Only the code goes back to the page (it becomes the QR image).
#[tauri::command]
async fn qr_start(s: State<'_, App>) -> R<Value> {
    let res = s
        .http
        .post(format!("{}/auth/qr", s.base))
        .header("X-StarHub-Client", "web")
        .json(&json!({"device":"Windows · 星集桌面"}))
        .send()
        .await
        .map_err(|_| "无法连接服务器")?;
    let v = data(res).await?;
    let code = v["code"].as_str().ok_or("服务异常")?.to_string();
    let secret = v["secret"].as_str().ok_or("服务异常")?.to_string();
    *s.qr.lock().unwrap() = Some((code.clone(), secret));
    Ok(json!({"code": code, "expiresIn": v["expiresIn"], "expiresAt": v["expiresAt"]}))
}
/// Polls the current ticket. On CONFIRMED the session is stored exactly like a password login;
/// an expired or used ticket is forgotten and reported as EXPIRED so the page asks for a new one.
#[tauri::command]
async fn qr_poll(s: State<'_, App>) -> R<Value> {
    let (code, secret) = s.qr.lock().unwrap().clone().ok_or("请刷新二维码")?;
    let _guard = s.auth.lock().await;
    let res = s
        .http
        .post(format!("{}/auth/qr/poll", s.base))
        .header("X-StarHub-Client", "web")
        .json(&json!({"code": code, "secret": secret}))
        .send()
        .await
        .map_err(|_| "无法连接服务器")?;
    let gone = res.status() == 410;
    let cookie = refresh_cookie(&res);
    let mut v = match data(res).await {
        Ok(v) => v,
        Err(e) if gone => {
            *s.qr.lock().unwrap() = None;
            return Ok(json!({"state": "EXPIRED", "message": e}));
        }
        Err(e) => return Err(e),
    };
    if v["state"] == "CONFIRMED" {
        *s.qr.lock().unwrap() = None;
        let mut grant = v["grant"].take();
        grant["cookie"] = json!(cookie.ok_or("未收到会话凭据")?);
        let profile = grant["user"].clone();
        s.persist(grant)?;
        return Ok(json!({"state": "CONFIRMED", "user": profile}));
    }
    Ok(json!({"state": v["state"], "scannedBy": v["scannedBy"]}))
}
#[tauri::command]
fn restore(s: State<App>) -> Value {
    s.session.lock().unwrap()["user"].clone()
}
#[tauri::command]
async fn logout(s: State<'_, App>) -> R<()> {
    let _guard = s.auth.lock().await;
    let old = s.session.lock().unwrap().clone();
    s.persist(Value::Null)?;
    if let Some(token) = old["accessToken"].as_str() {
        let _ = s
            .http
            .post(format!("{}/auth/logout", s.base))
            .bearer_auth(token)
            .header("X-StarHub-Client", "web")
            .timeout(std::time::Duration::from_secs(3))
            .send()
            .await;
    }
    Ok(())
}
/// The page may only reach chat and, since V0.24, its own account center: profile, privacy, password,
/// devices, sign-in history and the block list. Anything else (orders, admin, deletion) is refused.
fn allowed(method: &str, path: &str) -> bool {
    if path.contains("..") || path.contains(['%', '\\', '#']) {
        return false;
    }
    let route = path.split_once('?').map_or(path, |(r, _)| r);
    let id_after = |prefix: &str| {
        route.strip_prefix(prefix).is_some_and(|id| {
            !id.is_empty() && id.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        })
    };
    let chat = path.starts_with("/conversations") || path == "/im/unread";
    match method {
        "GET" => chat || matches!(route, "/me/account" | "/me/sessions" | "/me/logins" | "/me/blocks"),
        "POST" => chat || matches!(route, "/me/password" | "/me/sessions/revoke-others"),
        "PUT" => matches!(route, "/me/profile" | "/me/privacy") || id_after("/me/blocks/"),
        "DELETE" => id_after("/me/sessions/") || id_after("/me/blocks/"),
        _ => false,
    }
}
#[tauri::command]
async fn api(
    s: State<'_, App>,
    account: String,
    path: String,
    method: String,
    body: Option<Value>,
) -> R<Value> {
    if !allowed(&method, &path) {
        return Err("不支持的请求".into());
    }
    data(
        s.request(
            &account,
            &method,
            &path,
            body.map(|v| v.to_string().into_bytes()),
        )
        .await?,
    )
    .await
}
#[tauri::command]
fn notify(app: tauri::AppHandle, title: String, body: String) -> R<()> {
    app.notification()
        .builder()
        .title(title)
        .body(body)
        .show()
        .map_err(err)
}
fn main() {
    tauri::Builder::default()
        .plugin(tauri_plugin_notification::init())
        .setup(|app| {
            let port = std::env::var("STARHUB_DESKTOP_PORT")
                .ok()
                .and_then(|x| x.parse::<u16>().ok())
                .unwrap_or(8080);
            let root = app.path().app_local_data_dir()?.join(port.to_string());
            fs::create_dir_all(&root)?;
            let session = fs::read(root.join("session.bin"))
                .ok()
                .and_then(|v| protect(&v, false).ok())
                .and_then(|x| serde_json::from_slice(&x).ok())
                .unwrap_or(Value::Null);
            app.manage(App {
                root,
                base: format!("http://127.0.0.1:{port}/api/v1"),
                session: Mutex::new(session),
                auth: Default::default(),
                qr: Default::default(),
                http: reqwest::Client::builder()
                    .no_proxy()
                    .redirect(reqwest::redirect::Policy::none())
                    .timeout(std::time::Duration::from_secs(35))
                    .build()?,
            });
            realtime::start(app.handle().clone());
            use tauri::{menu::MenuBuilder, tray::TrayIconBuilder};
            let menu = MenuBuilder::new(app)
                .text("open", "打开星集")
                .text("exit", "退出")
                .build()?;
            TrayIconBuilder::new()
                .icon(app.default_window_icon().unwrap().clone())
                .tooltip("星集 · 消息")
                .menu(&menu)
                .on_menu_event(|app, e| {
                    if e.id.as_ref() == "exit" {
                        app.exit(0)
                    } else if let Some(w) = app.get_webview_window("main") {
                        let _ = w.show();
                        let _ = w.unminimize();
                        let _ = w.set_focus();
                    }
                })
                .build(app)?;
            Ok(())
        })
        .on_window_event(|win, event| match event {
            tauri::WindowEvent::DragDrop(tauri::DragDropEvent::Drop { paths, .. }) => {
                files::dropped(win.app_handle(), paths)
            }
            tauri::WindowEvent::CloseRequested { api, .. } => {
                api.prevent_close();
                let _ = win.hide();
            }
            _ => (),
        })
        .invoke_handler(tauri::generate_handler![
            login,
            qr_start,
            qr_poll,
            restore,
            logout,
            api,
            notify,
            cache::cached_list,
            cache::save_list,
            cache::cached_messages,
            cache::save_messages,
            files::choose_file,
            files::start_upload,
            files::download
        ])
        .run(tauri::generate_context!())
        .expect("无法启动星集");
}
#[test]
fn replace_overwrites_target() {
    let dir = std::env::temp_dir();
    let (a, b) = (
        dir.join(uuid::Uuid::new_v4().to_string()),
        dir.join(uuid::Uuid::new_v4().to_string()),
    );
    fs::write(&a, b"new").unwrap();
    fs::write(&b, b"old").unwrap();
    replace(&a, &b).unwrap();
    assert!(!a.exists());
    assert_eq!(fs::read(&b).unwrap(), b"new");
    fs::remove_file(b).unwrap();
}
#[test]
fn dpapi_roundtrip() {
    assert_eq!(
        protect(&protect(b"example", true).unwrap(), false).unwrap(),
        b"example"
    );
}
#[test]
fn api_allowlist() {
    assert!(allowed("GET", "/conversations?limit=20"));
    assert!(allowed("POST", "/im/unread"));
    assert!(allowed("GET", "/me/logins?limit=10&before=42"));
    assert!(allowed("PUT", "/me/profile"));
    assert!(allowed("PUT", "/me/blocks/12"));
    assert!(allowed("DELETE", "/me/sessions/aZ_9-x"));
    assert!(allowed("POST", "/me/sessions/revoke-others"));
    assert!(!allowed("DELETE", "/me/sessions/"));
    assert!(!allowed("DELETE", "/me/blocks/1/2"));
    assert!(!allowed("POST", "/me/deletion"));
    assert!(!allowed("GET", "/orders"));
    assert!(!allowed("PUT", "/me/blocks/%2e%2e"));
    assert!(!allowed("GET", "/conversations/../internal/admin/users"));
    assert!(!allowed("PATCH", "/me/profile"));
}
