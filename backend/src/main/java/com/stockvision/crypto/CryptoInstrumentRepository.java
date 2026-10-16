package com.stockvision.crypto;

import org.springframework.data.jpa.repository.JpaRepository;

public interface CryptoInstrumentRepository extends JpaRepository<CryptoInstrument, String> {
}
