package com.stockvision.jin10;

/** 金十游客注册/登录失败。code 为服务端返回码，1 表示成功（不会抛出）。 */
public class Jin10AuthException extends RuntimeException {
    private final int code;

    public Jin10AuthException(int code, String message) {
        super(message);
        this.code = code;
    }

    public int getCode() {
        return code;
    }
}
