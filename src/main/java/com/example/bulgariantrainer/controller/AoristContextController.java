package com.example.bulgariantrainer.controller;

import com.example.bulgariantrainer.dto.AoristContextDataset;
import com.example.bulgariantrainer.dto.AoristContextImportDtos.ConfirmRequest;
import com.example.bulgariantrainer.dto.AoristContextImportDtos.Preview;
import com.example.bulgariantrainer.dto.AoristContextImportDtos.Summary;
import com.example.bulgariantrainer.service.AoristContextImportService;
import com.example.bulgariantrainer.service.AoristContextService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/aorist-context")
public class AoristContextController {
    private final AoristContextService service;
    private final AoristContextImportService imports;

    public AoristContextController(AoristContextService service, AoristContextImportService imports) {
        this.service = service;
        this.imports = imports;
    }

    @GetMapping("/pilot")
    public AoristContextDataset.Preview pilot() {
        return new AoristContextDataset.Preview(service.loadPilot());
    }

    @PostMapping(value = "/imports/preview", consumes = "multipart/form-data")
    public Preview preview(@RequestParam("file") MultipartFile file) {
        return imports.preview(file);
    }

    @PostMapping("/imports/confirm")
    public Summary confirm(@Valid @RequestBody ConfirmRequest request) {
        return imports.confirm(request.importId());
    }
}
