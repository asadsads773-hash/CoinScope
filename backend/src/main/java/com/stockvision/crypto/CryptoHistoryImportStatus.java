package com.stockvision.crypto;

public record CryptoHistoryImportStatus(
        String state,
        String currentInstId,
        String currentBar,
        int completedBars,
        int totalBars,
        long importedPages,
        long importedCandles,
        String message) {
}
