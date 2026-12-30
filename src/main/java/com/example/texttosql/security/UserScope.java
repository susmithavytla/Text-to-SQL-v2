package com.example.texttosql.security;

/** An operator-provisioned login. Never deserialize the request body into this type. */
public record UserScope(
        String username,
        String role,
        long tenantId,
        Long subjectId,
        Long unitId,
        String domainId,
        java.util.UUID revision)
        implements java.io.Serializable {
    public UserScope(
            String username,
            String role,
            long tenantId,
            Long subjectId,
            Long unitId,
            String domainId) {
        this(username, role, tenantId, subjectId, unitId, domainId, null);
    }
}
