package com.wuwa.helper.core;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import android.security.keystore.StrongBoxUnavailableException;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 基于 Android Keystore (TEE/StrongBox) 的 AES-256-GCM 加解密工具。
 *
 * - 密钥不可导出，优先 StrongBox，失败回退 TEE / 普通 Keystore。
 * - IV 由 Keystore 每次随机生成，避免 IV 复用。
 * - 密文格式：v2:Base64(iv[12] + ciphertext + tag[16])
 *
 * 注意：密钥归属调用进程 UID。本类在 SystemUI 注入进程执行，
 * 故密钥归属 SystemUI UID；UI 进程必须通过 AIDL 调用，不可直接调用。
 *
 * 移植自 SIMUnlockMoudle（MikotoNetwork），增加安全级别检测。
 */
public final class PinCrypto {

    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "wuwa_pin_aes_v1";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String V2_PREFIX = "v2:";
    private static final int TAG_BITS = 128;
    private static final int IV_LEN = 12;

    /** 密钥实际所在的硬件安全级别（供界面展示）。 */
    public enum Strength {
        STRONGBOX("StrongBox（独立安全芯片）"),
        TEE("TEE（可信执行环境）"),
        SOFTWARE("软件 Keystore"),
        UNKNOWN("未知");

        public final String label;

        Strength(String label) {
            this.label = label;
        }
    }

    /** 加密结果：密文 + 实际使用的安全级别。 */
    public static final class EncryptResult {
        public final String ciphertext;
        public final Strength strength;

        EncryptResult(String ciphertext, Strength strength) {
            this.ciphertext = ciphertext;
            this.strength = strength;
        }
    }

    private PinCrypto() {}

    /** 加密，返回密文与实际安全级别。 */
    public static synchronized EncryptResult encrypt(String plainPin) throws Exception {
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

        String encoded = V2_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP);
        return new EncryptResult(encoded, keyStrength(key));
    }

    /** 仅返回密文（AIDL 便捷方法）。 */
    public static synchronized String encryptToText(String plainPin) throws Exception {
        return encrypt(plainPin).ciphertext;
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

    /** 读取当前密钥实际安全级别（优先 StrongBox，失败后此值即真实落点）。 */
    public static synchronized String keyStrengthLabel() throws Exception {
        return keyStrength(getOrCreateKey()).label;
    }

    private static Strength keyStrength(SecretKey key) throws Exception {
        KeyFactory factory = KeyFactory.getInstance(key.getAlgorithm(), ANDROID_KEYSTORE);
        KeyInfo info = (KeyInfo) factory.getKeySpec(key, KeyInfo.class);
        switch (info.getSecurityLevel()) {
            case KeyProperties.SECURITY_LEVEL_STRONGBOX:
                return Strength.STRONGBOX;
            case KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT:
                return Strength.TEE;
            case KeyProperties.SECURITY_LEVEL_SOFTWARE:
                return Strength.SOFTWARE;
            default:
                return Strength.UNKNOWN;
        }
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

        // 优先 StrongBox，失败回退 TEE / 普通 Keystore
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

    private static SecretKey generateWithSpec(KeyGenParameterSpec spec) throws Exception {
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
        kg.init(spec);
        return kg.generateKey();
    }
}
