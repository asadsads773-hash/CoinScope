package com.stockvision.crypto;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CryptoFundingObservationRepository extends JpaRepository<CryptoFundingObservation, String> {
    Optional<CryptoFundingObservation> findFirstByInstIdOrderByObservedAtDesc(String instId);
}
