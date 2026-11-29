package com.example.bulgariantrainer.repository;

import com.example.bulgariantrainer.entity.AoristContextImportReceipt;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface AoristContextImportReceiptRepository extends JpaRepository<AoristContextImportReceipt, UUID> {}
