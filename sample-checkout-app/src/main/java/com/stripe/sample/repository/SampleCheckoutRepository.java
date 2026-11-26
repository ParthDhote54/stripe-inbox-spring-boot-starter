package com.stripe.sample.repository;

import com.stripe.sample.domain.Entitlement;
import com.stripe.sample.domain.Order;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Repository
public class SampleCheckoutRepository {

    public enum EntitlementGrantResult {
        GRANTED,
        ALREADY_GRANTED
    }

    private static final String INSERT_ENTITLEMENT_SQL = """
        INSERT INTO entitlements (id, checkout_session_id, customer_id, entitlement_type, granted_at)
        VALUES (?, ?, ?, ?, ?)
        ON CONFLICT (checkout_session_id)
        DO NOTHING
        """;

    private static final String INSERT_ORDER_SQL = """
        INSERT INTO orders (id, order_number, checkout_session_id, customer_email, amount_cents, currency, status, created_at,
                            payment_status, customer_id, livemode)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (checkout_session_id)
        DO NOTHING
        """;

    private static final String SELECT_ENTITLEMENT_BY_SESSION_SQL = """
        SELECT id, checkout_session_id, customer_id, entitlement_type, granted_at
        FROM entitlements
        WHERE checkout_session_id = ?
        """;

    private final JdbcTemplate jdbcTemplate;

    public SampleCheckoutRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    /**
     * Atomically grants an entitlement using database-level uniqueness on checkout_session_id.
     */
    public EntitlementGrantResult grantEntitlement(Entitlement entitlement) {
        int rows = jdbcTemplate.update(
            INSERT_ENTITLEMENT_SQL,
            entitlement.id(),
            entitlement.checkoutSessionId(),
            entitlement.customerId(),
            entitlement.entitlementType(),
            Timestamp.from(entitlement.grantedAt())
        );
        return rows == 1 ? EntitlementGrantResult.GRANTED : EntitlementGrantResult.ALREADY_GRANTED;
    }

    public boolean createOrder(Order order) {
        int rows = jdbcTemplate.update(
            INSERT_ORDER_SQL,
            order.id(),
            order.orderNumber(),
            order.checkoutSessionId(),
            order.customerEmail(),
            order.amountCents(),
            order.currency(),
            order.status(),
            Timestamp.from(order.createdAt()),
            order.paymentStatus(), order.customerId(), order.livemode()
        );
        return rows == 1;
    }

    public Optional<Entitlement> findEntitlementBySessionId(String checkoutSessionId) {
        try {
            Entitlement entitlement = jdbcTemplate.queryForObject(
                SELECT_ENTITLEMENT_BY_SESSION_SQL,
                (rs, rowNum) -> new Entitlement(
                    rs.getObject("id", UUID.class),
                    rs.getString("checkout_session_id"),
                    rs.getString("customer_id"),
                    rs.getString("entitlement_type"),
                    rs.getTimestamp("granted_at").toInstant()
                ),
                checkoutSessionId
            );
            return Optional.ofNullable(entitlement);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    public long countEntitlements() {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM entitlements", Long.class);
        return count != null ? count : 0L;
    }

    public long countOrders() {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orders", Long.class);
        return count != null ? count : 0L;
    }

    public Optional<Order> findOrder(UUID id) {
        return jdbcTemplate.query("SELECT * FROM orders WHERE id = ?", ORDER_MAPPER, id).stream().findFirst();
    }

    public Optional<Order> lockOrderBySession(String sessionId) {
        return jdbcTemplate.query("SELECT * FROM orders WHERE checkout_session_id = ? FOR UPDATE",
            ORDER_MAPPER, sessionId).stream().findFirst();
    }

    public void markFulfilled(UUID id, String paymentStatus) {
        int changed = jdbcTemplate.update("""
            UPDATE orders SET status = 'FULFILLED', payment_status = ?
            WHERE id = ? AND status IN ('PENDING', 'PAID', 'FULFILLED')
            """, paymentStatus, id);
        if (changed != 1) throw new IllegalStateException("Order is not eligible for fulfillment");
    }

    public void setReturnTokenDigest(UUID id, String digest) {
        if (jdbcTemplate.update("UPDATE orders SET return_token_digest = ? WHERE id = ?", digest, id) != 1) {
            throw new IllegalArgumentException("Unknown order");
        }
    }

    public Optional<String> findReturnTokenDigest(UUID id) {
        return jdbcTemplate.query("SELECT return_token_digest FROM orders WHERE id = ?",
            (rs, row) -> rs.getString(1), id).stream().filter(Objects::nonNull).findFirst();
    }

    private static final RowMapper<Order> ORDER_MAPPER = (rs, row) -> new Order(
        rs.getObject("id", UUID.class), rs.getString("order_number"), rs.getString("checkout_session_id"),
        rs.getString("customer_email"), rs.getLong("amount_cents"), rs.getString("currency"),
        rs.getString("status"), rs.getTimestamp("created_at").toInstant(),
        rs.getString("payment_status"), rs.getString("customer_id"), rs.getBoolean("livemode"));
}
