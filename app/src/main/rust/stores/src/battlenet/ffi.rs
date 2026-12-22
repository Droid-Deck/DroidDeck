use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use jni::objects::{JClass, JObject, JString};
use jni::sys::{jlong, jstring};
use jni::JNIEnv;
use serde_json::json;

use super::install;
use crate::amazon::install::Stop;
use crate::ea::ffi::{new_string, read_string, Listener};

fn call(op: &str, request: &str) -> String {
    let parsed: serde_json::Value = serde_json::from_str(request).unwrap_or(serde_json::Value::Null);
    let field = |k: &str| parsed.get(k).and_then(|v| v.as_str()).unwrap_or("").to_string();
    let answer = match op {
        "describe" => install::describe(&field("product"), &field("region")).unwrap_or_else(|e| json!({ "error": e })),
        _ => json!({ "error": format!("unknown operation {op}") }),
    };
    answer.to_string()
}

#[no_mangle]
pub extern "system" fn Java_com_droiddeck_launcher_stores_battlenet_BattleNetNative_nativeCall(
    mut env: JNIEnv,
    _class: JClass,
    op: JString,
    request: JString,
) -> jstring {
    let op = read_string(&mut env, &op);
    let request = read_string(&mut env, &request);
    match catch_unwind(AssertUnwindSafe(|| call(&op, &request))) {
        Ok(text) => new_string(&mut env, &text),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_droiddeck_launcher_stores_battlenet_BattleNetNative_nativeInstall(
    mut env: JNIEnv,
    _class: JClass,
    request: JString,
    listener: JObject,
) -> jlong {
    if listener.is_null() {
        return 0;
    }
    let Ok(vm) = env.get_java_vm() else { return 0 };
    let Ok(target) = env.new_global_ref(&listener) else { return 0 };
    let listener = Listener { vm, target };
    let text = read_string(&mut env, &request);
    let parsed = serde_json::from_str::<serde_json::Value>(&text)
        .map_err(|_| "The install request could not be read".to_string())
        .and_then(|v| install::Request::from_json(&v));
    let request = match parsed {
        Ok(r) => r,
        Err(e) => {
            listener.complete(false, false, &e, "");
            return 0;
        }
    };
    let cancel = Arc::new(AtomicBool::new(false));
    let worker_cancel = Arc::clone(&cancel);
    let spawned = std::thread::Builder::new().name("battlenet-install".into()).spawn(move || {
        crate::priority::background();
        let result = catch_unwind(AssertUnwindSafe(|| install::run(&request, &worker_cancel, &listener)))
            .unwrap_or_else(|_| Err(Stop::Failed("The Battle.net install stopped on an internal error".into())));
        match result {
            Ok(done) => listener.complete(true, false, "", &done.to_json().to_string()),
            Err(Stop::Cancelled) => listener.complete(false, true, "cancelled", ""),
            Err(Stop::Failed(e)) => listener.complete(false, false, &e, ""),
        }
    });
    if spawned.is_err() {
        return 0;
    }
    Box::into_raw(Box::new(cancel)) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_droiddeck_launcher_stores_battlenet_BattleNetNative_nativeCancel(_env: JNIEnv, _class: JClass, handle: jlong) {
    let ptr = handle as *const Arc<AtomicBool>;
    if let Some(cancel) = unsafe { ptr.as_ref() } {
        cancel.store(true, Ordering::SeqCst);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_droiddeck_launcher_stores_battlenet_BattleNetNative_nativeRelease(_env: JNIEnv, _class: JClass, handle: jlong) {
    let ptr = handle as *mut Arc<AtomicBool>;
    if !ptr.is_null() {
        drop(unsafe { Box::from_raw(ptr) });
    }
}
