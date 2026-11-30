package com.sharewithus.gateway;

import org.springframework.data.jpa.repository.JpaRepository;

public interface DownloadTokenRepository extends JpaRepository<DownloadToken, String> {
}
