package com.example.texttosql.service;

import com.example.texttosql.exception.AccountProblem;
import com.example.texttosql.repository.IdentityStore;
import com.example.texttosql.security.LoginPasswords;
import com.example.texttosql.security.SourcePolicy;
import com.example.texttosql.security.UserScope;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public final class AccountService {
    private static final Logger log = LoggerFactory.getLogger(AccountService.class);
    private final IdentityStore identities;
    private final LoginPasswords passwords;
    private final SourcePolicy policy;

    public AccountService(IdentityStore identities, LoginPasswords passwords, SourcePolicy policy) {
        this.identities = identities;
        this.passwords = passwords;
        this.policy = policy;
    }

    public List<SourcePolicy.AccessOption> options() {
        return policy.accessOptions();
    }

    public void create(UserScope scope, String password) {
        checkUsername(scope.username());
        if (!policy.permits(scope)) throw AccountProblem.denied();
        try {
            if (!identities.create(scope, hash(password)))
                throw new AccountProblem(409, "LOGIN_EXISTS", "Choose an unused login.");
        } catch (DataIntegrityViolationException invalidTarget) {
            throw AccountProblem.invalid();
        }
        log.info("Created scoped login for domain={} role={}", scope.domainId(), scope.role());
    }

    public void status(String username, boolean enabled) {
        checkUsername(username);
        try {
            existing(identities.setEnabled(username, enabled));
        } catch (DataIntegrityViolationException missingTarget) {
            throw AccountProblem.invalid();
        }
        log.info("Changed login status enabled={}", enabled);
    }

    public void reset(String username, String password) {
        checkUsername(username);
        try {
            existing(identities.replacePassword(username, hash(password)));
        } catch (DataIntegrityViolationException missingTarget) {
            throw AccountProblem.invalid();
        }
        log.info("Reset login credentials");
    }

    private static void checkUsername(String username) {
        if ("admin".equals(username)) throw AccountProblem.denied();
        if (username == null || !username.matches("[a-z][a-z0-9]{0,30}"))
            throw AccountProblem.invalid();
    }

    private static void existing(boolean changed) {
        if (!changed) throw new AccountProblem(404, "LOGIN_NOT_FOUND", "No matching login.");
    }

    private String hash(String password) {
        if (!LoginPasswords.valid(password)) throw AccountProblem.invalid();
        return passwords.encode(password);
    }
}
