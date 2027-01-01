package com.stampysoft.photoGallery.config;

import jakarta.annotation.PostConstruct;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * Ensures the PostgreSQL sequences behind generated primary keys are not behind the ids already in use. This
 * prevents duplicate key errors when a sequence falls behind (e.g., after manual imports).
 * <p>
 * Sequences are only ever moved forward. One that is ahead of its table is normal - the newest rows were deleted -
 * and winding it back would hand a deleted photo's id to a new one, whose resized images would then share the old
 * one's URLs, which browsers have been told to cache for a year.
 */
@Component
@ConditionalOnProperty(name = "photoweb.sync-sequences-on-startup", havingValue = "true", matchIfMissing = true)
public class SequenceSynchronizer {
    private static final Logger log = LoggerFactory.getLogger(SequenceSynchronizer.class);

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate transaction;

    public SequenceSynchronizer(PlatformTransactionManager transactionManager) {
        transaction = new TransactionTemplate(transactionManager);
    }

    // Transactions are explicit because @Transactional does nothing on a @PostConstruct method: Spring calls it on
    // the bean itself, not through the proxy that would start one.
    @PostConstruct
    public void syncSequences() {
        // The sequences are named rather than looked up with pg_get_serial_sequence(), which returns null for
        // photo, category and photo_category_link: their defaults name the sequence as text, so Postgres doesn't
        // record that the column owns it.
        sync("photo", "photo_id", "photo_photo_id_seq");
        sync("category", "category_id", "category_category_id_seq");
        sync("photographer", "photographer_id", "photographer_photographer_id_seq");
        sync("photo_category_link", "photo_category_link_id", "photo_categor_photo_categor_seq");
        sync("comment", "comment_id", "comment_comment_id_seq");
    }

    /** Each table gets its own transaction, so that a problem with one doesn't undo or prevent the others. */
    private void sync(String table, String idColumn, String sequence) {
        try {
            List<?> moved = transaction.execute(status -> {
                em.createNativeQuery("CREATE SEQUENCE IF NOT EXISTS " + sequence).executeUpdate();
                // No rows, and so no setval, when the table is empty or the sequence is already far enough along.
                return em.createNativeQuery(
                        "SELECT setval('" + sequence + "', ids.max_id) " +
                        "FROM (SELECT MAX(" + idColumn + ") AS max_id FROM " + table + ") ids, " + sequence + " seq " +
                        "WHERE ids.max_id > seq.last_value OR (ids.max_id = seq.last_value AND NOT seq.is_called)")
                        .getResultList();
            });
            if (moved != null && !moved.isEmpty()) {
                log.info("Sequence {} was behind {}.{}; moved it up to {}", sequence, table, idColumn, moved.get(0));
            }
        } catch (Exception e) {
            log.warn("Could not synchronize sequence {} with {}.{}: {}", sequence, table, idColumn, e.toString());
        }
    }
}
