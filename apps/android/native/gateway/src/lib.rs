mod stack;

use jni::objects::{JByteArray, JObject};
use jni::sys::{jboolean, jbyteArray, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use stack::Gateway;
use std::ptr;

// Each handle is privately owned by one Kotlin worker. Calls, including close, are serialized
// on that worker. The JVM entry points never retain an array supplied by the caller.
#[no_mangle]
pub extern "system" fn Java_dev_offlineconnect_internet_NativeGateway_create(
    _: JNIEnv,
    _: JObject,
    network: jlong,
    seed: jlong,
) -> jlong {
    Box::into_raw(Box::new(Gateway::new(network as u64, seed as u64))) as jlong
}

#[no_mangle]
pub extern "system" fn Java_dev_offlineconnect_internet_NativeGateway_offer(
    env: JNIEnv,
    _: JObject,
    handle: jlong,
    bytes: JByteArray,
) -> jboolean {
    let gateway = unsafe { &mut *(handle as *mut Gateway) };
    match env.convert_byte_array(bytes) {
        Ok(bytes) if gateway.offer(&bytes) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_offlineconnect_internet_NativeGateway_poll(
    env: JNIEnv,
    _: JObject,
    handle: jlong,
) -> jbyteArray {
    let gateway = unsafe { &mut *(handle as *mut Gateway) };
    gateway
        .poll()
        .and_then(|bytes| env.byte_array_from_slice(&bytes).ok())
        .map_or(ptr::null_mut(), JByteArray::into_raw)
}

#[no_mangle]
pub extern "system" fn Java_dev_offlineconnect_internet_NativeGateway_destroy(
    _: JNIEnv,
    _: JObject,
    handle: jlong,
) {
    unsafe { drop(Box::from_raw(handle as *mut Gateway)) };
}
