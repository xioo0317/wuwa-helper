package com.wuwa.helper.core;

import android.annotation.SuppressLint;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.RemoteException;
import android.os.ResultReceiver;
import android.util.Log;

import androidx.annotation.NonNull;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;

/**
 * LSPosed API 102 模块入口。
 *
 * 加解密统一在 SystemUI 注入进程执行，Keystore 密钥归属 SystemUI UID。
 * 模块 UI 进程通过握手广播获取 AIDL Binder，密码明文只通过 Binder 传输，
 * 不进入系统广播队列，也不落盘。
 *
 * 本次修复（针对「加密返回为空」+「当前加密方式：未知」）：
 * 1. checkCaller 移进 try，校验失败统一转成 RemoteException 并带明确原因。
 *    AIDL 生成的 Stub.onTransact 没有 try/catch，SecurityException 会冒泡到
 *    Binder.execTransact 被吞掉、reply 为空，客户端 readException() 不抛、
 *    readString() 得到 null —— 这正是「返回空且不报错」的成因；
 * 2. UID 校验兼容 Android 11+ 包可见性：SystemUI 进程 getPackageUid 可能抛
 *    NameNotFoundException，此时降级为仅 token 校验（token 已是共享秘密，
 *    且握手广播已限定 package=com.android.systemui），不再硬失败；
 * 3. 关键路径打 log（TAG=WuwaCrypto），adb logcat -s WuwaCrypto 可看到
 *    callingUid / moduleUid / token 的真实值。
 */
public class WuwaCryptoModule extends XposedModule {

    private static final String TAG = "WuwaCrypto";

    // 必须与 UI 侧（MainActivity）保持一致
    private static final String ACTION_BIND_CRYPTO = "com.wuwa.helper.ACTION_BIND_CRYPTO";
    private static final String EXTRA_TOKEN = "token";
    private static final String EXTRA_RECEIVER = "receiver";
    private static final String EXTRA_BINDER = "binder";
    private static final String PREF_CONTROL_TOKEN = "control_token";
    private static final String MODULE_PACKAGE = "com.wuwa.helper";
    private static final String SYSTEMUI_PACKAGE = "com.android.systemui";
    private static final String PREF_GROUP = "wuwa_secure";

    /** 接口指纹：改动 AIDL 时同步改这里，用于确认 SystemUI 侧加载的 dex 版本。 */
    private static final String INTERFACE_FINGERPRINT =
            "IPinCryptoService v2 [encryptPin=1,decryptPin=2,keyStrength=3]";

    private IPinCryptoService.Stub cryptoStub;

    @Override
    public void onPackageReady(@NonNull PackageReadyParam param) {
        if (!SYSTEMUI_PACKAGE.equals(param.getPackageName()) || !param.isFirstPackage()) {
            return;
        }
        try {
            Method onCreate = Application.class.getDeclaredMethod("onCreate");
            hook(onCreate)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object res = chain.proceed();
                        if (chain.getThisObject() instanceof Application app) {
                            initInSystemUi(app);
                        }
                        return res;
                    });
            log(Log.INFO, TAG, "Hooked SystemUI Application.onCreate | " + INTERFACE_FINGERPRINT);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Hook failed", t);
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void initInSystemUi(Context context) {
        log(Log.INFO, TAG, "initInSystemUi: hook 生效，注册 AIDL 握手广播");
        // 注入共享 prefs，供 PinCrypto 持久化密钥真实落点（StrongBox / TEE）
        PinCrypto.setPrefs(getRemotePreferences(PREF_GROUP), context);
        initCryptoStub(context);

        // AIDL 握手广播：只回传 Binder，不传密码
        IntentFilter bindFilter = new IntentFilter(ACTION_BIND_CRYPTO);
        BroadcastReceiver bindReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                String token = intent.getStringExtra(EXTRA_TOKEN);
                SharedPreferences prefs = getRemotePreferences(PREF_GROUP);
                String savedToken = prefs.getString(PREF_CONTROL_TOKEN, null);
                if (savedToken == null || token == null || !savedToken.equals(token)) {
                    log(Log.WARN, TAG, "bindReceiver: token 不匹配，拒绝回传 Binder");
                    return;
                }

                ResultReceiver receiver = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        ? intent.getParcelableExtra(EXTRA_RECEIVER, ResultReceiver.class)
                        : intent.getParcelableExtra(EXTRA_RECEIVER);
                if (receiver == null || cryptoStub == null) {
                    log(Log.WARN, TAG, "bindReceiver: receiver 或 cryptoStub 为空");
                    return;
                }

                Bundle data = new Bundle();
                data.putBinder(EXTRA_BINDER, cryptoStub.asBinder());
                receiver.send(0, data);
                log(Log.INFO, TAG, "bindReceiver: 已回传 cryptoStub Binder");
            }
        };
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(bindReceiver, bindFilter, Context.RECEIVER_EXPORTED);
        } else {
            context.registerReceiver(bindReceiver, bindFilter);
        }
    }

    private void initCryptoStub(Context context) {
        if (cryptoStub != null) {
            return;
        }
        log(Log.INFO, TAG, "initCryptoStub: 创建 Stub | " + INTERFACE_FINGERPRINT);
        cryptoStub = new IPinCryptoService.Stub() {
            @Override
            public String encryptPin(String token, String pin) throws RemoteException {
                try {
                    checkCaller(context, token);
                    String cipher = PinCrypto.encryptToText(pin);
                    if (cipher == null || cipher.isEmpty()) {
                        throw new IllegalStateException("encryptToText returned empty");
                    }
                    log(Log.INFO, TAG, "encryptPin ok, cipherLen=" + cipher.length());
                    return cipher;
                } catch (Exception e) {
                    log(Log.ERROR, TAG, "encryptPin failed: " + e, e);
                    throw new RemoteException("encrypt failed: " + e);
                }
            }

            @Override
            public String decryptPin(String token, String cipher) throws RemoteException {
                try {
                    checkCaller(context, token);
                    String plain = PinCrypto.decrypt(cipher);
                    log(Log.INFO, TAG, "decryptPin ok");
                    return plain;
                } catch (Exception e) {
                    log(Log.ERROR, TAG, "decryptPin failed: " + e, e);
                    throw new RemoteException("decrypt failed: " + e);
                }
            }

            @Override
            public String keyStrength(String token) throws RemoteException {
                try {
                    checkCaller(context, token);
                    String label = PinCrypto.keyStrengthLabel();
                    log(Log.INFO, TAG, "keyStrength ok: " + label);
                    return label;
                } catch (Exception e) {
                    log(Log.ERROR, TAG, "keyStrength failed: " + e, e);
                    throw new RemoteException("keyStrength failed: " + e);
                }
            }
        };
    }

    /**
     * 双重校验：调用方 UID 必须是模块 UID，且 control_token 匹配。
     *
     * 抛 SecurityException；调用方必须把本方法放进 try 并转成 RemoteException，
     * 否则异常经 Binder 层被吞掉，UI 只会看到「加密返回为空」。
     */
    private void checkCaller(Context context, String token) {
        int callingUid = Binder.getCallingUid();
        try {
            int moduleUid = context.getPackageManager().getPackageUid(MODULE_PACKAGE, 0);
            log(Log.INFO, TAG, "checkCaller: callingUid=" + callingUid + ", moduleUid=" + moduleUid);
            if (callingUid != moduleUid) {
                throw new SecurityException("Caller uid not allowed: " + callingUid
                        + " (moduleUid=" + moduleUid + ")");
            }
        } catch (PackageManager.NameNotFoundException e) {
            // Android 11+ 包可见性：SystemUI 进程可能查不到模块包。
            // token 已是仅模块 UI 与 SystemUI 共享的秘密，且握手广播已限定接收方，
            // 此处降级为仅 token 校验，避免整个 AIDL 链路静默失败。
            log(Log.WARN, TAG, "checkCaller: getPackageUid 失败，降级为仅 token 校验 | " + e);
        }

        SharedPreferences prefs = getRemotePreferences(PREF_GROUP);
        String savedToken = prefs.getString(PREF_CONTROL_TOKEN, null);
        if (savedToken == null || token == null || !savedToken.equals(token)) {
            throw new SecurityException("token mismatch (saved="
                    + (savedToken == null ? "null" : "present") + ", got="
                    + (token == null ? "null" : "present") + ")");
        }
        log(Log.INFO, TAG, "checkCaller: 校验通过");
    }
}
