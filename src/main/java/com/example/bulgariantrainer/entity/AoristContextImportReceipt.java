package com.example.bulgariantrainer.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;

import java.util.UUID;

@Entity
@Table(name = "aorist_context_import_receipts")
public class AoristContextImportReceipt {
    @Id private UUID importId;
    @Lob @Column(nullable = false) private String summaryJson;

    protected AoristContextImportReceipt() {}

    public AoristContextImportReceipt(UUID importId, String summaryJson) {
        this.importId = importId;
        this.summaryJson = summaryJson;
    }

    public String getSummaryJson() { return summaryJson; }
}
