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
            log(Log.INFO, TAG, "Hooked SystemUI Application.onCreate");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Hook failed", t);
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void initInSystemUi(Context context) {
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
                    return;
                }

                ResultReceiver receiver = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        ? intent.getParcelableExtra(EXTRA_RECEIVER, ResultReceiver.class)
                        : intent.getParcelableExtra(EXTRA_RECEIVER);
                if (receiver == null || cryptoStub == null) {
                    return;
                }

                Bundle data = new Bundle();
                data.putBinder(EXTRA_BINDER, cryptoStub.asBinder());
                receiver.send(0, data);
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
        cryptoStub = new IPinCryptoService.Stub() {
            @Override
            public String encryptPin(String token, String pin) throws RemoteException {
                checkCaller(context, token);
                try {
                    return PinCrypto.encryptToText(pin);
                } catch (Exception e) {
                    throw new RemoteException("encrypt failed: " + e.getMessage());
                }
            }

            @Override
            public String decryptPin(String token, String cipher) throws RemoteException {
                checkCaller(context, token);
                try {
                    return PinCrypto.decrypt(cipher);
                } catch (Exception e) {
                    throw new RemoteException("decrypt failed: " + e.getMessage());
                }
            }

            @Override
            public String keyStrength(String token) throws RemoteException {
                checkCaller(context, token);
                try {
                    return PinCrypto.keyStrengthLabel();
                } catch (Exception e) {
                    throw new RemoteException("keyStrength failed: " + e.getMessage());
                }
            }
        };
    }

    /** 双重校验：调用方 UID 必须是模块 UID，且 control_token 匹配。 */
    private void checkCaller(Context context, String token) {
        int callingUid = Binder.getCallingUid();
        try {
            PackageManager pm = context.getPackageManager();
            int moduleUid = pm.getPackageUid(MODULE_PACKAGE, 0);
            if (callingUid != moduleUid) {
                throw new SecurityException("Caller uid not allowed: " + callingUid);
            }
        } catch (PackageManager.NameNotFoundException e) {
            throw new SecurityException("Module package not found");
        }

        SharedPreferences prefs = getRemotePreferences(PREF_GROUP);
        String savedToken = prefs.getString(PREF_CONTROL_TOKEN, null);
        if (savedToken == null || token == null || !savedToken.equals(token)) {
            throw new SecurityException("token mismatch");
        }
    }
}
