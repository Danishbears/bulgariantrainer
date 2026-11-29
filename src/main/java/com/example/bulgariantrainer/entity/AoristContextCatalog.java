package com.example.bulgariantrainer.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

@Entity
@Table(name = "aorist_context_catalogs")
public class AoristContextCatalog {
    @Id @Column(length = 100) private String datasetId;
    @Lob @Column(nullable = false) private String documentJson;
    @Version private Long version;

    protected AoristContextCatalog() {}

    public AoristContextCatalog(String datasetId, String documentJson) {
        this.datasetId = datasetId;
        this.documentJson = documentJson;
    }

    public String getDocumentJson() { return documentJson; }

    public void update(String documentJson) { this.documentJson = documentJson; }
}
