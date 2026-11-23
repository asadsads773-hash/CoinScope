package com.stockvision.crypto;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CryptoHistoryImportProgressRepository extends JpaRepository<CryptoHistoryImportProgress, String> {
    List<CryptoHistoryImportProgress> findAllByInstId(String instId);
}
