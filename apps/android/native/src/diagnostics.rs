//! Forward the same path breadcrumbs as logcat through the opt-in Kotlin sink.

use jni::{
    JNIEnv, JavaVM,
    objects::{GlobalRef, JClass, JObject, JValue},
};
use std::sync::OnceLock;

static SINK: OnceLock<(JavaVM, GlobalRef)> = OnceLock::new();

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_DiagnosticsBridge_registerNativeLog(
    env: JNIEnv,
    class: JClass,
) {
    if let (Ok(vm), Ok(class)) = (env.get_java_vm(), env.new_global_ref(class)) {
        let _ = SINK.set((vm, class));
    }
}

pub(crate) fn forward(message: &str) -> bool {
    let Some((vm, class)) = SINK.get() else {
        return false;
    };
    let Ok(mut env) = vm.attach_current_thread() else {
        return false;
    };
    let result = env.new_string(message).and_then(|message| {
        let message = JObject::from(message);
        env.call_static_method(
            <&JClass>::from(class.as_obj()),
            "nativeLog",
            "(Ljava/lang/String;)V",
            &[JValue::Object(&message)],
        )
    });
    if result.is_err() && env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
    result.is_ok()
}
