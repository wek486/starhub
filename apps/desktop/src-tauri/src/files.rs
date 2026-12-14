use super::*;
use sha2::{Digest, Sha256};
use std::{
    collections::VecDeque,
    fs::{self, File},
    io::{Read, Seek, Write},
    path::PathBuf,
    sync::{LazyLock, Mutex},
};
use tauri::{ipc::Channel, Emitter, Manager};
use uuid::Uuid;

const MAX: u64 = 50 * 1024 * 1024;
const TYPES: &[&str] = &["pdf", "txt", "png", "jpg", "jpeg", "zip"];

// Never reopen a webview-supplied path. Keep the exact file selected in the native dialog/drop.
struct Grant {
    owner: String,
    handle: String,
    name: String,
    file: File,
}
static GRANTS: LazyLock<Mutex<VecDeque<Grant>>> = LazyLock::new(Default::default);

fn valid_name(name: &str) -> bool {
    !name.starts_with('.')
        && !name.contains(['/', '\\', ':'])
        && name.trim() == name
        && name.rsplit_once('.').is_some_and(|(base, ext)| {
            base.chars().count() <= 140 && TYPES.contains(&ext.to_ascii_lowercase().as_str())
        })
}

fn grant(owner: &str, path: &Path) -> Result<Value, String> {
    let name = path
        .file_name()
        .and_then(|n| n.to_str())
        .filter(|n| valid_name(n))
        .ok_or("请选择 PDF、TXT、PNG、JPEG 或 ZIP 文件")?
        .to_owned();
    if !fs::symlink_metadata(path).map_err(err)?.is_file() {
        return Err("只能选择普通文件".into());
    }
    let file = File::open(path).map_err(err)?;
    let meta = file.metadata().map_err(err)?;
    let size = meta.len();
    if !meta.is_file() || !(1..=MAX).contains(&size) {
        return Err("文件须为 1 字节至 50 MiB".into());
    }
    let handle = Uuid::new_v4().to_string();
    let value = json!({"handle":handle,"name":name,"size":size});
    let mut grants = GRANTS.lock().map_err(err)?;
    if grants.len() >= 64 {
        grants.pop_front();
    }
    grants.push_back(Grant {
        owner: owner.to_owned(),
        handle,
        name,
        file,
    });
    Ok(value)
}

/// Debug builds only: the isolated live test (apps/desktop/tests/live.mjs) cannot drive native
/// dialogs, so STARHUB_DESKTOP_TEST_DIR stands in for them. Release builds never read it.
#[cfg(debug_assertions)]
fn test_dir() -> Option<PathBuf> {
    std::env::var_os("STARHUB_DESKTOP_TEST_DIR").map(PathBuf::from)
}
#[cfg(not(debug_assertions))]
fn test_dir() -> Option<PathBuf> {
    None
}

#[tauri::command]
pub async fn choose_file(account: String, s: State<'_, App>) -> Result<Option<Value>, String> {
    s.check(&account)?;
    if let Some(dir) = test_dir() {
        return grant(&account, &dir.join("pick.txt")).map(Some);
    }
    let Some(p) = rfd::AsyncFileDialog::new()
        .add_filter("聊天文件", TYPES)
        .pick_file()
        .await
    else {
        return Ok(None);
    };
    s.check(&account)?;
    grant(&account, p.path()).map(Some)
}

pub fn dropped(app: &tauri::AppHandle, paths: &[PathBuf]) {
    let Some(account) = app.state::<App>().account().ok() else {
        return;
    };
    let files: Vec<_> = paths
        .iter()
        .take(64)
        .filter_map(|p| grant(&account, p).ok())
        .collect();
    let _ = app.emit("files-dropped", files);
}

fn read_grant(account: &str, handle: &str) -> Result<(String, Vec<u8>), String> {
    let mut grants = GRANTS.lock().map_err(err)?;
    let g = grants
        .iter_mut()
        .find(|g| g.owner == account && g.handle == handle)
        .ok_or("文件授权失效，请重新选择")?;
    g.file.rewind().map_err(err)?;
    let mut data = vec![];
    (&mut g.file)
        .take(MAX + 1)
        .read_to_end(&mut data)
        .map_err(err)?;
    if !(1..=MAX).contains(&(data.len() as u64)) {
        return Err("文件大小已改变，请重新选择".into());
    }
    Ok((g.name.clone(), data))
}

fn uuid(id: &str) -> Result<String, String> {
    Uuid::parse_str(id)
        .map(|u| u.to_string())
        .map_err(|_| "文件编号无效".into())
}

#[tauri::command]
pub async fn start_upload(
    account: String,
    conversation_id: String,
    handle: String,
    on_progress: Channel<u32>,
    s: State<'_, App>,
) -> Result<String, String> {
    s.check(&account)?;
    let conversation = conversation_id.parse::<i64>().map_err(err)?;
    let _ = on_progress.send(0);
    let (name, bytes) = read_grant(&account, &handle)?;
    let digest = format!("{:x}", Sha256::digest(&bytes));
    // Re-selecting identical bytes after restart reuses the upload. Server receipts win over stale local ones.
    let key = format!("upload:{conversation}:{digest}:{name}");
    let old = cache::get(&s.db(&account)?, &key)?;
    let mut state = Value::Null;
    if let Some(id) = old["uploadId"].as_str() {
        let path = format!("/im/files/{}", uuid(id)?);
        let r = s.request(&account, "GET", &path, None).await?;
        if r.status() != reqwest::StatusCode::NOT_FOUND {
            state = data(r).await?;
        }
    }
    if !matches!(state["state"].as_str(), Some("UPLOADING" | "READY")) {
        let start =
            json!({"conversationId":conversation,"name":name,"size":bytes.len(),"sha256":digest});
        state = data(
            s.request(
                &account,
                "POST",
                "/im/files",
                Some(start.to_string().into_bytes()),
            )
            .await?,
        )
        .await?;
        cache::put(&s.db(&account)?, &key, state.clone())?;
    }
    let id = uuid(state["uploadId"].as_str().ok_or("上传编号缺失")?)?;
    if state["state"] != "READY" {
        let size = state["partSize"]
            .as_u64()
            .filter(|n| (1..=MAX).contains(n))
            .ok_or("分片大小无效")? as usize;
        for (index, chunk) in bytes.chunks(size).enumerate() {
            if !state["parts"]
                .as_array()
                .ok_or("缺少分片信息")?
                .contains(&json!(index))
            {
                let path = format!("/im/files/{id}/parts/{index}");
                state = data(
                    s.request(&account, "PUT", &path, Some(chunk.to_vec()))
                        .await?,
                )
                .await?;
                cache::put(&s.db(&account)?, &key, state.clone())?;
            }
            let _ =
                on_progress.send((99 * ((index + 1) * size).min(bytes.len()) / bytes.len()) as u32);
        }
        let path = format!("/im/files/{id}/complete");
        state = data(s.request(&account, "POST", &path, None).await?).await?;
        if state["state"] != "READY" {
            return Err("文件未就绪".into());
        }
        cache::put(&s.db(&account)?, &key, state)?;
    }
    let _ = on_progress.send(100);
    Ok(id)
}

#[tauri::command]
pub async fn download(
    account: String,
    file_id: String,
    name: String,
    sha256: String,
    on_progress: Channel<u32>,
    s: State<'_, App>,
) -> Result<(), String> {
    s.check(&account)?;
    if !valid_name(&name) {
        return Err("文件名无效".into());
    }
    let path = format!("/im/files/{}/download", uuid(&file_id)?);
    let target = match test_dir() {
        Some(dir) => dir.join("saved").join(&name),
        None => rfd::AsyncFileDialog::new()
            .set_file_name(&name)
            .save_file()
            .await
            .ok_or("已取消保存")?
            .path()
            .to_path_buf(),
    };
    let target = target.as_path();
    if target.extension() != Path::new(&name).extension() {
        return Err("请保留原文件扩展名".into());
    }
    let _ = on_progress.send(0);
    let mut r = s
        .request(&account, "GET", &path, None)
        .await?
        .error_for_status()
        .map_err(err)?;
    let total = r
        .content_length()
        .filter(|n| (1..=MAX).contains(n))
        .ok_or("文件大小无效")?;
    let temp = target.with_file_name(format!(".{}.part", Uuid::new_v4()));
    let mut file = File::create_new(&temp).map_err(err)?;
    let result: Result<(), String> = async {
        let mut digest = Sha256::new();
        let mut count = 0u64;
        while let Some(chunk) = r.chunk().await.map_err(err)? {
            count += chunk.len() as u64;
            if count > total {
                return Err("文件长度超过预期".into());
            }
            digest.update(&chunk);
            file.write_all(&chunk).map_err(err)?;
            let _ = on_progress.send((99 * count / total) as u32);
        }
        if count != total || format!("{:x}", digest.finalize()) != sha256 {
            return Err("文件校验失败".into());
        }
        s.check(&account)?;
        file.sync_all().map_err(err)?;
        drop(file);
        replace(&temp, target)?;
        let _ = on_progress.send(100);
        Ok(())
    }
    .await;
    if result.is_err() {
        let _ = fs::remove_file(temp);
    }
    result
}

#[test]
fn selected_file_is_account_scoped() {
    let path = std::env::temp_dir().join(format!("{}.txt", Uuid::new_v4()));
    fs::write(&path, b"starhub").unwrap();
    let g = grant("1", &path).unwrap();
    let handle = g["handle"].as_str().unwrap();
    assert!(read_grant("2", handle).is_err());
    assert_eq!(read_grant("1", handle).unwrap().1, b"starhub");
    assert!(!valid_name("../file.txt"));
    assert!(!valid_name("file.txt.exe"));
    GRANTS.lock().unwrap().retain(|g| g.handle != handle);
    fs::remove_file(path).unwrap();
}
