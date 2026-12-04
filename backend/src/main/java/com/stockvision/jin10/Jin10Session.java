package com.stockvision.jin10;

/** 网关登录会话：gatewayKey 用于 7201 网关鉴权，游客 ID 一并下发。 */
record Jin10Session(String gatewayKey, long guestId, long userId, String gatewayIp, int gatewayPort,
        String account, String hardwareId) {
}
