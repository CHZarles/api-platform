package platform.api.key;

import java.time.Instant;
import java.util.UUID;

public record KeyMetadata(UUID id, Instant createdAt, Instant revokedAt) { }
