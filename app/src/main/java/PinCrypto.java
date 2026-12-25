package com.wuwa.helper.core;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.security.keystore.StrongBoxUnavailableException;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.Provider;
import java.security.Security;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 基于 Android Keystore（AES-256-GCM）的加解密工具，对照上游 SIMUnlockMoudle（MikotoNetwork）实现。
 *
 * - 密钥不可导出，优先 StrongBox，失败回退 TEE / 普通 Keystore。
 * - IV 由 Keystore 每次随机生成，避免 IV 复用。
 * - 密文格式：v2:Base64(iv[12] + ciphertext + tag[16])
 *
 * 注意：密钥归属调用进程 UID。本类在 SystemUI 注入进程执行，
 * 故密钥归属 SystemUI UID；UI 进程必须通过 AIDL 调用，不可直接调用。
 */
public final class PinCrypto {

    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "wuwa_pin_aes_v1";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String V2_PREFIX = "v2:";
    private static final int TAG_BITS = 128;
    private static final int IV_LEN = 12;

    private PinCrypto() {}

    /** 加密，返回密文。 */
    public static synchronized String encrypt(String plainPin) throws Exception {
        if (plainPin == null) {
            plainPin = "";
        }
        SecretKey key = getOrCreateKey();

        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        // 不传 IV，让 Keystore 随机生成，避免 IV 重用
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] iv = cipher.getIV();
        if (iv == null || iv.length == 0) {
            throw new IllegalStateException("Keystore returned empty IV");
        }

        byte[] cipherBytes = cipher.doFinal(plainPin.getBytes(StandardCharsets.UTF_8));
        byte[] combined = new byte[iv.length + cipherBytes.length];
        System.arraycopy(iv, 0, combined, 0, iv.length);
        System.arraycopy(cipherBytes, 0, combined, iv.length, cipherBytes.length);

        return V2_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP);
    }

    /** 解密。仅支持 v2 格式；其他格式返回空字符串。 */
    public static synchronized String decrypt(String encoded) throws Exception {
        if (encoded == null || encoded.isEmpty() || !encoded.startsWith(V2_PREFIX)) {
            return "";
        }
        byte[] combined = Base64.decode(encoded.substring(V2_PREFIX.length()), Base64.NO_WRAP);
        if (combined.length < IV_LEN + 16) {
            return "";
        }
        byte[] iv = Arrays.copyOfRange(combined, 0, IV_LEN);
        byte[] cipherBytes = Arrays.copyOfRange(combined, IV_LEN, combined.length);

        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(TAG_BITS, iv));
        return new String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8);
    }

    private static synchronized SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            java.security.Key key = ks.getKey(KEY_ALIAS, null);
            if (key instanceof SecretKey) {
                return (SecretKey) key;
            }
        }
        return generateKey();
    }

    private static SecretKey generateKey() throws Exception {
        KeyGenParameterSpec.Builder builder = new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
        )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false);

        // 优先 StrongBox，失败回退 TEE / 普通 Keystore。
        try {
            builder.setIsStrongBoxBacked(true);
            return generateWithSpec(builder.build());
        } catch (StrongBoxUnavailableException e) {
            builder.setIsStrongBoxBacked(false);
            return generateWithSpec(builder.build());
        } catch (Exception e) {
            // 部分设备抛 ProviderException 包装 StrongBoxUnavailableException
            builder.setIsStrongBoxBacked(false);
            return generateWithSpec(builder.build());
        }
    }

    /**
     * 生成 Keystore 密钥。始终使用 KeyGenParameterSpec（即 TEE/Keystore 路径），
     * 不引入软件派生密钥。若按 provider 名查找 KeyGenerator.AES 失败，
     * 再依次尝试 Provider 对象与 JCA 默认优先级，覆盖 ROM 对 provider 注册的差异。
     */
    private static SecretKey generateWithSpec(KeyGenParameterSpec spec) throws Exception {
        // 1) 标准写法：按 provider 名
        try {
            return generate(KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,
                    ANDROID_KEYSTORE), spec);
        } catch (java.security.NoSuchAlgorithmException ignored) {
            // 落到下面的兼容路径
        }

        // 2) 直接传 Provider 对象
        Provider provider = Security.getProvider(ANDROID_KEYSTORE);
        if (provider != null) {
            try {
                return generate(KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,
                        provider), spec);
            } catch (Exception ignored) {
            }
        }

        // 3) 不指定 provider，按 JCA 优先级查找能接受 KeyGenParameterSpec 的实现
        for (Provider p : Security.getProviders()) {
            try {
                return generate(KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, p), spec);
            } catch (Exception ignored) {
            }
        }
        try {
            return generate(KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES), spec);
        } catch (Exception ignored) {
        }

        throw new java.security.NoSuchAlgorithmException(
                "no KeyGenerator accepting KeyGenParameterSpec for AES");
    }

    private static SecretKey generate(KeyGenerator kg, KeyGenParameterSpec spec) throws Exception {
        kg.init(spec);
        return kg.generateKey();
    }
}
