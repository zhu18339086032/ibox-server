package com.ibox.utils;

import java.util.List;
import java.util.function.Consumer;

/**
 * Parses collection names from announcement content.
 */
public interface AnnouncementContentParser {

    /**
     * Parses collection names from a single announcement.
     *
     * @param title announcement title
     * @param category announcement category
     * @param content announcement detail content
     * @return parsed collection names
     */
    List<String> parseCollectionNames(String title, String category, String content);

    /** Names that the title alone identifies as purchase candidates. */
    List<String> parseEarlyTitleCollectionNames(String title, String category);

    /** Emits confirmed names as each body section is parsed. */
    List<String> parseCollectionNamesIncrementally(String title, String category, String content, Consumer<String> onName);

    /**
     * Parses collection names from a synthesis announcement.
     *
     * @param content announcement content
     * @return parsed collection names
     */
    List<String> parseSynthesisAnnouncement(String content);
}
