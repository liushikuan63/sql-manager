package com.sqlmanager.entity;

import lombok.Data;

import java.time.LocalDateTime;

/** Read-only row used by the EXP-15B S1 compatibility path. */
@Data
public class DataSourceCredentialVersion {
    private Long dataSourceId;
    private Long versionNo;
    private String keyId;
    private String cipherText;
    private String credentialDigest;
    private String digestAlgorithm;
    private Long createdBy;
    private LocalDateTime createdAt;
}
