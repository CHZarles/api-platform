package platform.identity.auth;

import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.TransactionException;

public final class PasswordUpgradeAuthenticationProvider extends DaoAuthenticationProvider {

    private final PlatformUserDetailsService users;

    public PasswordUpgradeAuthenticationProvider(PlatformUserDetailsService users, PasswordEncoder passwordEncoder) {
        super(users);
        this.users = users;
        setPasswordEncoder(passwordEncoder);
    }

    @Override
    protected Authentication createSuccessAuthentication(Object principal, Authentication authentication,
                                                         UserDetails details) {
        PlatformUserPrincipal user = (PlatformUserPrincipal) details;
        if (getPasswordEncoder().upgradeEncoding(details.getPassword())) {
            String password = authentication.getCredentials().toString();
            String newHash = getPasswordEncoder().encode(password);
            if (!replacePasswordHashIfUnchanged(user, newHash)) {
                user = recheckCredentials(user, password);
                if (getPasswordEncoder().upgradeEncoding(user.getPassword())
                        && !replacePasswordHashIfUnchanged(user, newHash)) {
                    throw new CredentialUpdateException();
                }
            }
        }
        // 在过滤器成功路径写入安全上下文或轮换会话之前复查，失败不产生新身份。
        try {
            if (!users.isAuthenticationCurrent(user)) {
                throw new BadCredentialsException("Bad credentials");
            }
        } catch (DataAccessException | TransactionException exception) {
            throw new CredentialReadException(exception);
        }
        return super.createSuccessAuthentication(user, authentication, user);
    }

    private PlatformUserPrincipal recheckCredentials(PlatformUserPrincipal previous, String password) {
        PlatformUserPrincipal current;
        try {
            current = (PlatformUserPrincipal) users.loadUserByUsername(previous.getUsername());
        } catch (UsernameNotFoundException exception) {
            throw new BadCredentialsException("Bad credentials");
        } catch (DataAccessException | TransactionException exception) {
            throw new CredentialReadException(exception);
        }
        if (!previous.getId().equals(current.getId()) || !current.isEnabled()
                || previous.getAuthVersion() != current.getAuthVersion()
                || !getPasswordEncoder().matches(password, current.getPassword())) {
            throw new BadCredentialsException("Bad credentials");
        }
        return current;
    }

    private boolean replacePasswordHashIfUnchanged(PlatformUserPrincipal user, String newHash) {
        try {
            return users.replacePasswordHashIfUnchanged(user, newHash);
        } catch (DataAccessException | TransactionException exception) {
            throw new CredentialUpdateException();
        }
    }

    public static final class CredentialUpdateException extends AuthenticationServiceException {
        public CredentialUpdateException() {
            super("credential update failed");
        }
    }
}
