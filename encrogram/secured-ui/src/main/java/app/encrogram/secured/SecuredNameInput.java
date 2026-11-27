package app.encrogram.secured;

import app.encrogram.core.api.SecuredNames;

/**
 * Which way the Connect sheet takes what the user typed (pure Java, JVM-tested in {@code SecuredNameInputTest}).
 * Names are off: always {@link Path#LINK}, exactly as before @names. Names on: {@link SecuredNames#looksLikeName}
 * decides name or link, and {@link SecuredNames#label} decides whether a name is usable.
 */
final class SecuredNameInput {

    enum Path { LINK, NAME, BAD_NAME }

    private SecuredNameInput() {}

    static Path pathOf(boolean namesEnabled, String input, String suffix) {
        if (!namesEnabled || !SecuredNames.looksLikeName(input)) return Path.LINK;
        return SecuredNames.label(input, suffix) != null ? Path.NAME : Path.BAD_NAME;
    }
}
