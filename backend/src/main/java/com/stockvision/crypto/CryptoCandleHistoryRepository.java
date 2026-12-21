package com.stockvision.crypto;

import java.util.List;
import java.time.Instant;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CryptoCandleHistoryRepository extends JpaRepository<CryptoCandleHistory, String> {
    List<CryptoCandleHistory> findByInstIdAndBarOrderByCandleTimeDesc(String instId, String bar, Pageable pageable);
    List<CryptoCandleHistory> findByInstIdAndBarAndCandleTimeBeforeOrderByCandleTimeDesc(
            String instId, String bar, Instant before, Pageable pageable);
    boolean existsByInstIdAndBarAndCandleTimeBefore(String instId, String bar, Instant before);

    long countByInstIdAndBarAndConfirmedTrueAndCandleTimeGreaterThanEqualAndCandleTimeLessThan(
            String instId, String bar, Instant start, Instant end);
}
