package com.example.texttosql.security;

import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

/** Both form login and HTTP Basic authenticate against the same live identity directory. */
@Service
public final class QuestionUsers implements UserDetailsService {
    private final IdentityDirectory store;
    private final SourcePolicy policy;

    public QuestionUsers(IdentityDirectory store, SourcePolicy policy) {
        this.store = store;
        this.policy = policy;
    }

    static final class Account extends User {
        private final UserScope scope;

        Account(IdentityDirectory.Login login) {
            super(
                    login.scope().username(),
                    login.hash(),
                    "ADMIN".equals(login.scope().role())
                            ? AuthorityUtils.createAuthorityList("ROLE_ADMIN")
                            : AuthorityUtils.createAuthorityList(
                                    "ROLE_" + login.scope().role(), "ASK"));
            scope = login.scope();
        }
    }

    @Override
    public User loadUserByUsername(String username) {
        try {
            if (username == null || !username.matches("[a-z][a-z0-9]{0,30}")) throw unavailable();
            var login = store.findEnabled(username).orElseThrow(QuestionUsers::unavailable);
            var scope = login.scope();
            if ("ADMIN".equals(scope.role()) ? !"admin".equals(username) : !policy.permits(scope))
                throw unavailable();
            return new Account(login);
        } catch (DataAccessException unavailable) {
            throw new InternalAuthenticationServiceException("Login service unavailable");
        }
    }

    private static UsernameNotFoundException unavailable() {
        return new UsernameNotFoundException("Login unavailable");
    }

    public boolean current(Authentication actor) {
        return actor.getPrincipal() instanceof Account account && store.current(account.scope);
    }

    public UserScope resolve(Authentication actor) {
        if (actor != null
                && actor.isAuthenticated()
                && actor.getPrincipal() instanceof Account account
                && policy.permits(account.scope)) return account.scope;
        throw new org.springframework.security.access.AccessDeniedException("Scope unavailable");
    }
}
