package com.wuwa.helper.core;

interface IPinCryptoService {
    String encryptPin(String token, String pin);
    String decryptPin(String token, String cipher);
    String keyStrength(String token);
}
