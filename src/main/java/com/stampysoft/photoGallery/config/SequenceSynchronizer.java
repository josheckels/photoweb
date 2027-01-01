package com.stampysoft.photoGallery.config;

import jakarta.annotation.PostConstruct;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ensures PostgreSQL sequences for SERIAL/IDENTITY columns are in sync with the
 * current max primary key values. This prevents duplicate key errors when a sequence
 * falls behind (e.g., after manual imports).
 */
@Component
@ConditionalOnProperty(name = "photoweb.sync-sequences-on-startup", havingValue = "true", matchIfMissing = true)
public class SequenceSynchronizer {
    private static final Logger log = LoggerFactory.getLogger(SequenceSynchronizer.class);

    @PersistenceContext
    private EntityManager em;

    @PostConstruct
    @Transactional
    public void syncSequences() {
        try {
            // Ensure our application-managed sequence for photo IDs exists and is ahead of current max
            ensurePhotoSequence();
            // Also attempt to sync any legacy SERIAL/IDENTITY sequences if present
            sync("photo", "photo_id");
            sync("category", "category_id");
            sync("photographer", "photographer_id");
            sync("photo_category_link", "photo_category_link_id");
            sync("comment", "comment_id");
        } catch (Exception e) {
            log.warn("Sequence synchronization failed: {}", e.toString());
        }
    }

    private void ensurePhotoSequence() {
        // Ensure the existing DB sequence (from SERIAL) is set appropriately.
        // If it does not exist, create it so Hibernate's SEQUENCE generator can use it.
        em.createNativeQuery("CREATE SEQUENCE IF NOT EXISTS photo_photo_id_seq").executeUpdate();
        Number max = (Number) em.createNativeQuery("SELECT COALESCE(MAX(photo_id), 0) FROM photo").getSingleResult();
        long next = max.longValue() + 1L;
        em.createNativeQuery("SELECT setval('photo_photo_id_seq', " + next + ", false)")
                .getSingleResult();
        if (log.isDebugEnabled()) {
            log.debug("Ensured sequence photo_photo_id_seq is set to {}", next);
        }
    }

    private void sync(String table, String idColumn) {
        // Use a single SQL statement to set the sequence to MAX(id) so that nextval returns MAX+1.
        // pg_get_serial_sequence is safe even if the default sequence name changes.
        String sql = "SELECT setval(\n" +
                "    pg_get_serial_sequence(:tableName, :idColumn),\n" +
                "    COALESCE((SELECT MAX(" + idColumn + ") FROM " + table + "), 0) + 1,\n" +
                "    false\n" +
                ")";
        em.createNativeQuery(sql)
                .setParameter("tableName", table)
                .setParameter("idColumn", idColumn)
                .getSingleResult();
        if (log.isDebugEnabled()) {
            log.debug("Synchronized sequence for {}.{}", table, idColumn);
        }
    }
}
