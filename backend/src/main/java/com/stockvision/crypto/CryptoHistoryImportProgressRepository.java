package com.stockvision.crypto;

import org.springframework.data.jpa.repository.JpaRepository;

public interface CryptoHistoryImportProgressRepository extends JpaRepository<CryptoHistoryImportProgress, String> {
}
