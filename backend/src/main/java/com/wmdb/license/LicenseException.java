package com.wmdb.license;

/**
 * 授权码无法通过校验时抛出，message 可直接展示给管理员。
 */
public class LicenseException extends RuntimeException {

    public LicenseException(String message) {
        super(message);
    }

    public LicenseException(String message, Throwable cause) {
        super(message, cause);
    }
}
