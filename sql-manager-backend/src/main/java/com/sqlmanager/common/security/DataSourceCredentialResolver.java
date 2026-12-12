package com.sqlmanager.common.security;

import com.sqlmanager.entity.DataSource;
import com.sqlmanager.service.DataSourceCredentialReadService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Resolves exactly the credential selected by the datasource current-version pointer. */
@Component
public class DataSourceCredentialResolver {

    private final DataSourcePasswordCipher cipher;
    private DataSourceCredentialReadService versioned;

    public DataSourceCredentialResolver(DataSourcePasswordCipher cipher) {
        this.cipher = cipher;
    }

    @Autowired
    public void setVersionedCredentialReader(DataSourceCredentialReadService value) {
        this.versioned = value;
    }

    public boolean isVersioned(Long datasourceId) {
        return versioned != null && versioned.isVersioned(datasourceId);
    }

    public void assertLegacySnapshotCredentialUnchanged(DataSource source) {
        if (versioned != null) versioned.assertLegacySnapshotCredentialUnchanged(source);
    }

    public String password(DataSource source) {
        if (source == null || source.getId() == null) throw new IllegalArgumentException("datasource identity required");
        if (versioned != null && versioned.isVersioned(source.getId())) return versioned.password(source);
        return cipher.decrypt(source.getPassword());
    }
}
