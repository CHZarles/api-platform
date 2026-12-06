package platform.identity.user;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import java.time.Instant;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataAccessException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;
import platform.identity.auth.UserResponse;
import platform.identity.auth.SessionPrincipal;

@Service
class AccountCreationService {

    enum Failure { USERNAME_EXISTS, ROLLED_BACK, OUTCOME_UNKNOWN }

    record Result(UserResponse user, Failure failure, Throwable cause) {
    }

    private static final String USERNAME_CONSTRAINT = "uk_platform_user_username";

    private final EntityManager entityManager;
    private final PasswordEncoder passwordEncoder;
    private final TransactionTemplate transaction;
    private final ManagementAuthority authority;

    AccountCreationService(EntityManager entityManager, PasswordEncoder passwordEncoder, PlatformTransactionManager manager,
                           ManagementAuthority authority) {
        this.entityManager = entityManager;
        this.passwordEncoder = passwordEncoder;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setName("account-creation");
        this.transaction.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction.setTimeout(5);
        this.authority = authority;
    }

    Result create(String username, String password, SessionPrincipal actor, Instant expiresAt) {
        String passwordHash = passwordEncoder.encode(password);
        try {
            return transaction.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    PlatformUser user = new PlatformUser(username, passwordHash, Role.USER);
                    entityManager.persist(user);
                    entityManager.flush();
                    return new Result(new UserResponse(user.getId().toString(), username, Role.USER.name()), null, null);
                } catch (DataAccessException | PersistenceException | TransactionException failure) {
                    status.setRollbackOnly();
                    Failure outcome = isUsernameConflict(failure) ? Failure.USERNAME_EXISTS : Failure.ROLLED_BACK;
                    return new Result(null, outcome, failure);
                }
            });
        } catch (CannotCreateTransactionException | UnexpectedRollbackException failure) {
            return new Result(null, Failure.ROLLED_BACK, failure);
        } catch (TransactionException | DataAccessException | PersistenceException failure) {
            return new Result(null, Failure.OUTCOME_UNKNOWN, failure);
        }
    }

    private static boolean isUsernameConflict(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation
                    && USERNAME_CONSTRAINT.equalsIgnoreCase(violation.getConstraintName())) {
                return true;
            }
        }
        return false;
    }
}
