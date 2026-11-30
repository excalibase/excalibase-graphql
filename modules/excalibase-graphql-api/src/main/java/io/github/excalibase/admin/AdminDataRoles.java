package io.github.excalibase.admin;

import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.security.Principal;

import java.util.Set;
import java.util.TreeSet;

/** The roles the data browser may view as: {@code anon} and each role the permission document names, never a client's word. */
final class AdminDataRoles {

    private AdminDataRoles() {
    }

    /** Sorted, without {@code service}: that is the default view, not a role to pick. */
    static Set<String> viewable(PermissionProvider provider, String projectId) {
        Set<String> roles = new TreeSet<>();
        roles.add(Principal.ANON);
        if (provider != null && provider.configured()) {
            PermissionSet document = provider.permissionsFor(projectId);
            document.tables().forEach(rule -> roles.add(rule.role()));
            document.functionPermissions().forEach(grant -> roles.add(grant.role()));
        }
        roles.removeIf(role -> !Principal.isValidRoleName(role) || Principal.SERVICE.equals(role));
        return roles;
    }
}
