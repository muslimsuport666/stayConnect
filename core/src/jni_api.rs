//! JNI-мост для приложения: Kotlin держит handle движка и передаёт записи журнала.
//! Класс: com.stayconnect.app.p2p.NotaryCore.

use jni::objects::{JByteArray, JClass, JObjectArray, JString};
use jni::sys::{jbyteArray, jlong};
use jni::JNIEnv;

use crate::Engine;

unsafe fn engine<'a>(handle: jlong) -> &'a mut Engine {
    &mut *(handle as *mut Engine)
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_NotaryCore_ncreate(
    mut env: JNIEnv,
    _class: JClass,
    seed: JByteArray,
    admin_hex: JString,
) -> jlong {
    let seed = match env.convert_byte_array(&seed) {
        Ok(v) if v.len() == 32 => v,
        _ => return 0,
    };
    let mut s = [0u8; 32];
    s.copy_from_slice(&seed);
    let admin: String = match env.get_string(&admin_hex) {
        Ok(j) => j.into(),
        Err(_) => return 0,
    };
    let eng = Box::new(Engine::new(s, admin));
    Box::into_raw(eng) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_NotaryCore_ndestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut Engine));
        }
    }
}

/// rows: Array<ByteArray> — записи журнала в порядке seq.
#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_NotaryCore_nload(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    rows: JObjectArray,
) {
    if handle == 0 {
        return;
    }
    let len = env.get_array_length(&rows).unwrap_or(0);
    let mut out: Vec<Vec<u8>> = Vec::with_capacity(len as usize);
    for i in 0..len {
        if let Ok(obj) = env.get_object_array_element(&rows, i) {
            let ba = JByteArray::from(obj);
            if let Ok(v) = env.convert_byte_array(&ba) {
                out.push(v);
            }
        }
    }
    unsafe { engine(handle) }.load(&out);
}

/// submit: тег 1 = успех ‖ запись; тег 0 = отказ ‖ u16 code ‖ сообщение.
#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_NotaryCore_nsubmit(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    req: JByteArray,
) -> jbyteArray {
    let req = env.convert_byte_array(&req).unwrap_or_default();
    let out = match unsafe { engine(handle) }.submit(&req) {
        Ok(entry) => {
            let mut o = Vec::with_capacity(entry.len() + 1);
            o.push(1u8);
            o.extend_from_slice(&entry);
            o
        }
        Err(rej) => {
            let mut o = Vec::with_capacity(rej.msg.len() + 3);
            o.push(0u8);
            o.push((rej.code >> 8) as u8);
            o.push(rej.code as u8);
            o.extend_from_slice(rej.msg.as_bytes());
            o
        }
    };
    env.byte_array_from_slice(&out)
        .map(|a| a.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_NotaryCore_ninfo(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jbyteArray {
    let out = unsafe { engine(handle) }.info();
    env.byte_array_from_slice(&out)
        .map(|a| a.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_NotaryCore_nchallenge(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jbyteArray {
    match unsafe { engine(handle) }.challenge() {
        Ok(out) => env
            .byte_array_from_slice(&out)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        Err(error) => {
            let _ = env.throw_new("java/lang/SecurityException", error.to_string());
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_NotaryCore_nlastSeq(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jlong {
    unsafe { engine(handle) }.last_seq() as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_NotaryCore_nnotaryHex<'a>(
    env: JNIEnv<'a>,
    _class: JClass,
    handle: jlong,
) -> jni::sys::jstring {
    let hex = unsafe { engine(handle) }.notary_hex.clone();
    env.new_string(hex)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

// ---------------- Выборы нотариуса: com.stayconnect.app.p2p.ElectionCore ----------------

use crate::consensus::Consensus;
use jni::sys::{jboolean, jint, JNI_FALSE, JNI_TRUE};

unsafe fn cons<'a>(handle: jlong) -> &'a mut Consensus {
    &mut *(handle as *mut Consensus)
}

fn bytes_out(env: &JNIEnv, b: &[u8]) -> jbyteArray {
    env.byte_array_from_slice(b)
        .map(|a| a.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_ecreate(
    env: JNIEnv,
    _class: JClass,
    seed: JByteArray,
) -> jlong {
    let seed = match env.convert_byte_array(&seed) {
        Ok(v) if v.len() == 32 => v,
        _ => return 0,
    };
    let mut s = [0u8; 32];
    s.copy_from_slice(&seed);
    Box::into_raw(Box::new(Consensus::with_seed(s))) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_edestroy(_env: JNIEnv, _class: JClass, h: jlong) {
    if h != 0 {
        unsafe { drop(Box::from_raw(h as *mut Consensus)) }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_eheartbeat(
    env: JNIEnv,
    _class: JClass,
    h: jlong,
    now: jlong,
) -> jbyteArray {
    let out = unsafe { cons(h) }.heartbeat(now);
    bytes_out(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_eaddHeartbeat(
    env: JNIEnv,
    _class: JClass,
    h: jlong,
    raw: JByteArray,
    now: jlong,
) -> jboolean {
    let raw = env.convert_byte_array(&raw).unwrap_or_default();
    if unsafe { cons(h) }.add_heartbeat(&raw, now) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_eneeds(
    _env: JNIEnv,
    _class: JClass,
    h: jlong,
    now: jlong,
) -> jboolean {
    if unsafe { cons(h) }.needs_election(now) { JNI_TRUE } else { JNI_FALSE }
}

/// Пусто — голосовать не за кого; иначе u32 len ‖ голос ‖ итог (может быть пустым).
#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_evote(
    env: JNIEnv,
    _class: JClass,
    h: jlong,
    now: jlong,
) -> jbyteArray {
    let out = match unsafe { cons(h) }.vote_self(now) {
        None => Vec::new(),
        Some((vote, elect)) => {
            let mut o = (vote.len() as u32).to_be_bytes().to_vec();
            o.extend_from_slice(&vote);
            if let Some(e) = elect {
                o.extend_from_slice(&e);
            }
            o
        }
    };
    bytes_out(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_eaddVote(
    env: JNIEnv,
    _class: JClass,
    h: jlong,
    raw: JByteArray,
    now: jlong,
) -> jbyteArray {
    let raw = env.convert_byte_array(&raw).unwrap_or_default();
    let out = unsafe { cons(h) }.add_vote(&raw, now).unwrap_or_default();
    bytes_out(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_eapply(
    env: JNIEnv,
    _class: JClass,
    h: jlong,
    raw: JByteArray,
    now: jlong,
) -> jboolean {
    let raw = env.convert_byte_array(&raw).unwrap_or_default();
    if unsafe { cons(h) }.apply_elect(&raw, now) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_eterm(_env: JNIEnv, _class: JClass, h: jlong) -> jlong {
    unsafe { cons(h) }.term() as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_enotary(
    env: JNIEnv,
    _class: JClass,
    h: jlong,
) -> jbyteArray {
    let out = unsafe { cons(h) }.notary().map(|k| k.to_vec()).unwrap_or_default();
    bytes_out(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_eme(env: JNIEnv, _class: JClass, h: jlong) -> jbyteArray {
    let out = unsafe { cons(h) }.me();
    bytes_out(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_elastElect(
    env: JNIEnv,
    _class: JClass,
    h: jlong,
) -> jbyteArray {
    let out = unsafe { cons(h) }.last_elect().to_vec();
    bytes_out(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_elive(
    _env: JNIEnv,
    _class: JClass,
    h: jlong,
    now: jlong,
) -> jint {
    unsafe { cons(h) }.live_count(now) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_ElectionCore_ebehind(_env: JNIEnv, _class: JClass, h: jlong) -> jboolean {
    if unsafe { cons(h) }.behind() { JNI_TRUE } else { JNI_FALSE }
}

// ---------------- Yggdrasil-lite: com.stayconnect.app.p2p.YggCore ----------------

unsafe fn ygg(handle: jlong) -> &'static mut crate::ygg::YggRuntime {
    &mut *(handle as *mut crate::ygg::YggRuntime)
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_YggCore_ncreate(
    mut env: JNIEnv,
    _class: JClass,
    seed: JByteArray,
    target: jint,
    lan_slots: jint,
) -> jlong {
    let seed = match env.convert_byte_array(&seed) {
        Ok(v) if v.len() == 32 => v,
        _ => return 0,
    };
    let mut key = [0u8; 32];
    key.copy_from_slice(&seed);
    Box::into_raw(Box::new(crate::ygg::YggRuntime::open(
        key,
        target.max(1) as usize,
        lan_slots.max(0) as usize,
    ))) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_YggCore_ndestroy(_env: JNIEnv, _class: JClass, handle: jlong) {
    if handle != 0 {
        unsafe { drop(Box::from_raw(handle as *mut crate::ygg::YggRuntime)) }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_YggCore_naddress(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jni::sys::jstring {
    let hex = unsafe { ygg(handle) }.address_hex();
    env.new_string(hex)
        .map(|value| value.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_YggCore_nlisten(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    port: jint,
) {
    unsafe { ygg(handle) }.listen(port as u16);
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_YggCore_nimportPeerList(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    json: JByteArray,
) -> jint {
    let json = env.convert_byte_array(&json).unwrap_or_default();
    unsafe { ygg(handle) }.import_peer_list(&json) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_YggCore_npeerCount(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    unsafe { ygg(handle) }.peer_count() as jint
}

#[no_mangle]
pub extern "system" fn Java_com_stayconnect_app_p2p_YggCore_naddPeer(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    uri: JString,
    lan: jint,
) -> jbyteArray {
    let uri: String = match env.get_string(&uri) {
        Ok(value) => value.into(),
        Err(_) => return env.byte_array_from_slice(&[0])
            .map(|value| value.into_raw())
            .unwrap_or(std::ptr::null_mut()),
    };
    let ok = unsafe { ygg(handle) }
        .add_peer(&uri, lan != 0)
        .is_ok();
    env.byte_array_from_slice(&[if ok { 1 } else { 0 }])
        .map(|value| value.into_raw())
        .unwrap_or(std::ptr::null_mut())
}
