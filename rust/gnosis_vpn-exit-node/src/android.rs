//! JNI for `org.gnosisvpn.stub.ExitNative`, loaded as `libgvpnexit.so` in the app's `:exit` process only.

use std::ffi::{CStr, CString, c_char};
use std::io::{self, Write};
use std::path::PathBuf;

use jni::EnvUnowned;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JClass, JObject, JString};

/// What may be logged on a phone: nothing but these modules, which know the node and never its clients (owner rule,
/// 2026-12-16). An allow list, because the libraries put what a client asked for, or its pseudonym, into warnings and errors.
const FILTER: &str = "off,hoprd=info,gvpnexit=info,hopr_strategy::channel_lifecycle=info,hopr_chain_connector=info,blokli_client=error";

unsafe extern "C" {
    fn __android_log_write(prio: i32, tag: *const c_char, text: *const c_char) -> i32;
}

struct Logcat(Vec<u8>);

impl Write for Logcat {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.0.extend_from_slice(buf);
        Ok(buf.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        let text = String::from_utf8_lossy(&std::mem::take(&mut self.0)).trim_end().replace('\0', " ");
        if let Ok(text) = CString::new(text)
            && !text.is_empty()
        {
            let tag: &CStr = c"gvpnexit";
            // SAFETY: both are valid NUL-terminated strings for the call.
            unsafe { __android_log_write(4, tag.as_ptr(), text.as_ptr()) };
        }
        Ok(())
    }
}

impl Drop for Logcat {
    fn drop(&mut self) {
        let _ = self.flush();
    }
}

/// `init(context)`, once, before `run`: the log, and the JVM and Context for DNS and for the certificate verifier.
#[jni::jni_mangle("org.gnosisvpn.stub.ExitNative")]
pub fn init<'l>(mut env: EnvUnowned<'l>, _class: JClass<'l>, context: JObject<'l>) {
    use tracing_subscriber::prelude::*;
    let log = tracing_subscriber::fmt::layer()
        .without_time()
        .with_ansi(false)
        .with_writer(|| Logcat(Vec::new()))
        .with_filter(tracing_subscriber::EnvFilter::new(FILTER));
    // the operator's revenue: amounts only, kept on the phone (ledger.rs), never logged
    let _ = tracing_subscriber::registry().with(log).with(crate::Revenue.with_filter(crate::revenue_filter())).try_init();
    // A panic ends the process (hoprd's profile); its message would go to stderr, which Android discards.
    std::panic::set_hook(Box::new(|panic| {
        // where, not what: a message can carry data
        let at = panic.location().map(|l| format!("{}:{}", l.file(), l.line())).unwrap_or_default();
        tracing::error!("PANIC at {at}\n{}", std::backtrace::Backtrace::force_capture());
        crate::status::panicked(&at);
    }));
    env.with_env(|env| {
        // hoprd resolves every session's target with hickory, which reads the phone's DNS servers through this context.
        let app = env.new_global_ref(&context)?;
        // SAFETY: the JVM and the leaked global reference live as long as the process, and this runs once.
        unsafe { ndk_context::initialize_android_context(env.get_java_vm()?.get_raw().cast(), app.as_raw().cast()) };
        std::mem::forget(app);
        rustls_platform_verifier::android::init_with_env(env, context)
    })
    .resolve::<ThrowRuntimeExAndDefault>();
}

/// `run(home, provingFiles)`: blocks while the exit runs; returns only when it failed (status.json says why).
#[jni::jni_mangle("org.gnosisvpn.stub.ExitNative")]
pub fn run<'l>(mut env: EnvUnowned<'l>, _class: JClass<'l>, home: JString<'l>, proving_files: JString<'l>) {
    let paths = env
        .with_env(|env| -> jni::errors::Result<_> {
            Ok(Some((PathBuf::from(home.try_to_string(env)?), PathBuf::from(proving_files.try_to_string(env)?))))
        })
        .resolve::<ThrowRuntimeExAndDefault>();
    if let Some((home, proving_files)) = paths {
        let _ = crate::run(&home, &proving_files);
    }
}

/// `stop()`: ends this process. hoprd saves its state on SIGTERM and then dies of it.
#[jni::jni_mangle("org.gnosisvpn.stub.ExitNative")]
pub fn stop<'l>(_env: EnvUnowned<'l>, _class: JClass<'l>) {
    // SAFETY: signals this process only.
    unsafe { libc::kill(libc::getpid(), libc::SIGTERM) };
}
