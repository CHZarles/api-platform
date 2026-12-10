package platform.api.key;

import java.util.List;
import java.util.UUID;

public record KeyPage(List<KeyMetadata> items, UUID nextAfter) { }
