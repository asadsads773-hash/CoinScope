package com.stockvision.quant;

enum OkxTradingEnvironment {
    DEMO("模拟盘"),
    REAL("实盘");

    private final String label;

    OkxTradingEnvironment(String label) {
        this.label = label;
    }

    String label() {
        return label;
    }

    String gatewayName() {
        return "OKX_" + name();
    }

    String tableSql(String sql) {
        return this == REAL ? sql.replace("quant_live_", "quant_real_") : sql;
    }
}
