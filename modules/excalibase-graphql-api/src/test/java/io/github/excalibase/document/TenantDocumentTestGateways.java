package io.github.excalibase.document;

import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.permissions.PermissionProvider;

import javax.net.ssl.SSLContext;

/** Lets a test in another package build the multi-tenant document gateway around engines of its own. */
public final class TenantDocumentTestGateways {

    private TenantDocumentTestGateways() {
    }

    public static TenantDocumentGateway of(DynamicDataSourceManager databases, PermissionProvider permissions,
                                           TenantDocumentEngines.EngineBuilder builder) {
        return new TenantDocumentGateway(databases, permissions, builder, pem -> (SSLContext) null,
                new TenantDocumentEngines.Limits(5_000, 30), "postgres");
    }
}
