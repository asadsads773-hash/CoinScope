package com.stockvision.jin10;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 金十行情接入配置。行情只能通过交易侠自定义二进制网关（默认 7201）获取，
 * 网关登录需要 gatewayKey；未显式配置 key 时由游客注册/登录自动换取。
 */
@ConfigurationProperties("coinscope.jin10")
public class Jin10Properties {
    /** 是否启用金十行情采集。 */
    private boolean enabled = true;
    /** 网关心跳间隔。 */
    private Duration heartbeatInterval = Duration.ofSeconds(25);
    /** 行情最长陈旧时间，超过该时间的缓存报价在状态接口中标记为过期。 */
    private Duration quoteStaleAfter = Duration.ofSeconds(90);
    /** 默认订阅的品种代码。 */
    private List<String> instruments = new ArrayList<>(List.of(
            "XAUUSD.GOODS", "XAGUSD.GOODS", "USOIL.GOODS",
            "DJI.INDEX", "SPX.INDEX", "NAS.INDEX", "HSI.INDEX",
            "DXY.NYF", "EURUSD.NY$", "USDJPY.NY$", "GBPUSD.NY$",
            "BTCUSD.RCT", "ETHUSD.RCT"));

    private final Gateway gateway = new Gateway();
    private final Auth auth = new Auth();
    private final QuoteWall quoteWall = new QuoteWall();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getHeartbeatInterval() {
        return heartbeatInterval;
    }

    public void setHeartbeatInterval(Duration heartbeatInterval) {
        this.heartbeatInterval = heartbeatInterval;
    }

    public Duration getQuoteStaleAfter() {
        return quoteStaleAfter;
    }

    public void setQuoteStaleAfter(Duration quoteStaleAfter) {
        this.quoteStaleAfter = quoteStaleAfter;
    }

    public List<String> getInstruments() {
        return instruments;
    }

    public void setInstruments(List<String> instruments) {
        this.instruments = instruments;
    }

    public Gateway getGateway() {
        return gateway;
    }

    public Auth getAuth() {
        return auth;
    }

    public QuoteWall getQuoteWall() {
        return quoteWall;
    }

    public static class Gateway {
        /** 首选网关地址，支持 wss:// 与 ws://。 */
        private String url = "wss://tm-qtg.jiaoyixia.com:7201";
        /** 首选通道连不上时依次尝试的备用地址（官方明文网关 IP）。 */
        private List<String> fallbackUrls = new ArrayList<>(List.of(
                "ws://118.31.104.116:7201", "ws://121.199.1.228:7201"));
        /** 直接指定网关密钥；留空则走游客注册登录自动获取。 */
        private String key = "";
        /** 使用既有密钥时对应的游客 ID / 用户 ID，网关鉴权需要。 */
        private long guestId;
        private long userId;
        /** 设备标识，留空则随机生成并在进程内复用。 */
        private String hardwareId = "";
        /** 应用版本号，需与官网前端一致，否则鉴权失败。 */
        private int appVersion = 3288;
        /** 平台类型，Web 为 7。 */
        private int platformType = 7;
        /** 建连超时。 */
        private Duration connectTimeout = Duration.ofSeconds(8);
        /** 重连最大退避时间。 */
        private Duration maxReconnectDelay = Duration.ofSeconds(30);

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public List<String> getFallbackUrls() {
            return fallbackUrls;
        }

        public void setFallbackUrls(List<String> fallbackUrls) {
            this.fallbackUrls = fallbackUrls;
        }

        public String getKey() {
            return key;
        }

        public void setKey(String key) {
            this.key = key;
        }

        public long getGuestId() {
            return guestId;
        }

        public void setGuestId(long guestId) {
            this.guestId = guestId;
        }

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }

        public String getHardwareId() {
            return hardwareId;
        }

        public void setHardwareId(String hardwareId) {
            this.hardwareId = hardwareId;
        }

        public int getAppVersion() {
            return appVersion;
        }

        public void setAppVersion(int appVersion) {
            this.appVersion = appVersion;
        }

        public int getPlatformType() {
            return platformType;
        }

        public void setPlatformType(int platformType) {
            this.platformType = platformType;
        }

        public Duration getConnectTimeout() {
            return connectTimeout;
        }

        public void setConnectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
        }

        public Duration getMaxReconnectDelay() {
            return maxReconnectDelay;
        }

        public void setMaxReconnectDelay(Duration maxReconnectDelay) {
            this.maxReconnectDelay = maxReconnectDelay;
        }
    }

    public static class Auth {
        /** 游客注册/登录接口地址。 */
        private String baseUrl = "https://login.jiaoyixia.com";
        /** 关闭后只使用配置里的静态密钥，不再尝试游客注册。 */
        private boolean registerEnabled = true;
        /** 前端使用的应用版本字符串，登录报文会下发给服务端。 */
        private String appVersion = "2.1.4";
        /** 请求超时。 */
        private Duration timeout = Duration.ofSeconds(10);

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public boolean isRegisterEnabled() {
            return registerEnabled;
        }

        public void setRegisterEnabled(boolean registerEnabled) {
            this.registerEnabled = registerEnabled;
        }

        public String getAppVersion() {
            return appVersion;
        }

        public void setAppVersion(String appVersion) {
            this.appVersion = appVersion;
        }

        public Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(Duration timeout) {
            this.timeout = timeout;
        }
    }

    public static class QuoteWall {
        /** 行情墙品种清单（仅代码与分组，不含报价）。 */
        private String url = "https://cdn.jin10.com/jiaoyixia/config/quoteWall/quoteWallNew.json";
        /** 清单缓存时间。 */
        private Duration cacheTtl = Duration.ofMinutes(10);

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public Duration getCacheTtl() {
            return cacheTtl;
        }

        public void setCacheTtl(Duration cacheTtl) {
            this.cacheTtl = cacheTtl;
        }
    }
}
