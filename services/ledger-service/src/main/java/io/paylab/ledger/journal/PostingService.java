package io.paylab.ledger.journal;

import io.paylab.api.ledger.CapturePostingCommand;
import io.paylab.api.ledger.PostingResult;
import io.paylab.api.ledger.TrialBalanceLine;
import io.paylab.api.ledger.TrialBalanceReport;
import io.paylab.common.Money;
import io.paylab.ledger.journal.JournalLine.Direction;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Append-only posting engine. The only statements this class issues against journal tables
 * are INSERT and SELECT — the no-UPDATE/no-DELETE rule is structural, not conventional.
 */
@Service
public class PostingService {

    public static final String ENTRY_CAPTURE = "CAPTURE";
    public static final String ENTRY_REFUND = "REFUND";
    public static final String ENTRY_SETTLEMENT = "SETTLEMENT";

    private final JdbcTemplate jdbc;

    public PostingService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Every entry must sum to zero per currency — the double-entry invariant. */
    static void assertBalanced(List<JournalLine> lines) {
        Map<String, BigDecimal> netByCurrency = new HashMap<>();
        for (JournalLine line : lines) {
            netByCurrency.merge(line.currency(), line.signedAmount(), BigDecimal::add);
        }
        for (Map.Entry<String, BigDecimal> e : netByCurrency.entrySet()) {
            if (e.getValue().compareTo(BigDecimal.ZERO) != 0) {
                throw new IllegalArgumentException("unbalanced posting: " + e.getKey() + " nets to " + e.getValue());
            }
        }
    }

    /**
     * Books the capture as one balanced journal entry, idempotent per payment: if a CAPTURE
     * entry already exists it is returned with {@code alreadyPosted=true} and nothing is
     * written. The entry has five legs across two currencies:
     * <pre>
     * source ccy:  DEBIT  payer wallet        amount + fee   (payer pays principal + fee)
     *              CREDIT fee revenue         fee            (house keeps the fee)
     *              CREDIT fx p&amp;l              amount         (house takes in source funds)
     * target ccy:  DEBIT  fx p&amp;l              targetAmount   (house pays out converted funds)
     *              CREDIT settlement clearing targetAmount   (awaiting merchant settlement)
     * </pre>
     * Each currency nets to zero independently; the FX spread stays behind in fx p&amp;l.
     */
    @Transactional
    public PostingResult postCapture(CapturePostingCommand cmd) {
        validateCapture(cmd);
        Optional<String> existing = findEntry(cmd.getPaymentId(), ENTRY_CAPTURE);
        if (existing.isPresent()) {
            return new PostingResult(existing.get(), true);
        }

        BigDecimal amount = cmd.getAmount();
        BigDecimal fee = cmd.getFeeAmount();
        BigDecimal targetAmount = cmd.getTargetAmount();
        String src = cmd.getSourceCurrency();
        String dst = cmd.getTargetCurrency();

        ensureAccounts(List.of(
                new AccountRef(Accounts.payerWallet(cmd.getPayerId()), Accounts.TYPE_PAYER_WALLET, cmd.getPayerId()),
                new AccountRef(
                        Accounts.merchantPayable(cmd.getMerchantId()),
                        Accounts.TYPE_MERCHANT_PAYABLE,
                        cmd.getMerchantId()),
                new AccountRef(Accounts.FX_PNL, Accounts.TYPE_FX_PNL, null),
                new AccountRef(Accounts.FEE_REVENUE, Accounts.TYPE_FEE_REVENUE, null),
                new AccountRef(Accounts.SETTLEMENT_CLEARING, Accounts.TYPE_SETTLEMENT_CLEARING, null)));

        List<JournalLine> lines = new ArrayList<>();
        // source currency legs
        lines.add(new JournalLine(Accounts.payerWallet(cmd.getPayerId()), src, Direction.DEBIT, amount.add(fee)));
        if (fee.signum() > 0) {
            lines.add(new JournalLine(Accounts.FEE_REVENUE, src, Direction.CREDIT, fee));
        }
        lines.add(new JournalLine(Accounts.FX_PNL, src, Direction.CREDIT, amount));
        // target currency legs
        lines.add(new JournalLine(Accounts.FX_PNL, dst, Direction.DEBIT, targetAmount));
        lines.add(new JournalLine(Accounts.SETTLEMENT_CLEARING, dst, Direction.CREDIT, targetAmount));

        assertBalanced(lines);
        return insertEntry(cmd.getPaymentId(), ENTRY_CAPTURE, cmd.getFxQuoteId(), lines);
    }

    /**
     * Books a full refund by loading the original CAPTURE legs and flipping each direction —
     * a compensating REFUND entry, never an update or delete of the capture. Idempotent per
     * payment; fails if no CAPTURE entry exists to reverse.
     */
    @Transactional
    public PostingResult postRefund(String paymentId) {
        requirePaymentId(paymentId);
        Optional<String> existingRefund = findEntry(paymentId, ENTRY_REFUND);
        if (existingRefund.isPresent()) {
            return new PostingResult(existingRefund.get(), true);
        }
        String captureEntryId = findEntry(paymentId, ENTRY_CAPTURE)
                .orElseThrow(() -> new IllegalStateException("no CAPTURE entry to refund for payment " + paymentId));

        List<JournalLine> reversed =
                loadLines(captureEntryId).stream().map(JournalLine::reversed).toList();
        assertBalanced(reversed);
        return insertEntry(paymentId, ENTRY_REFUND, null, reversed);
    }

    /**
     * Aggregates every journal line into per-account, per-currency debit/credit totals and
     * reports whether each currency nets to zero — the system-wide health check that the
     * double-entry invariant holds across all postings ever made.
     *
     * <p>LEFT JOIN, because a line can outlive its account row: under Seata AT a capture may see
     * (and rely on) an account row another, still open, global transaction inserted. If that one
     * rolls back, the row is deleted. An inner join would then drop the surviving lines from the
     * report and show the books out of balance.
     */
    @Transactional(readOnly = true)
    public TrialBalanceReport trialBalance() {
        List<TrialBalanceLine> lines = jdbc.query("""
                SELECT l.account_id, a.type, l.currency,
                       SUM(CASE WHEN l.direction = 'DEBIT' THEN l.amount ELSE 0 END) AS debit_total,
                       SUM(CASE WHEN l.direction = 'CREDIT' THEN l.amount ELSE 0 END) AS credit_total
                FROM journal_lines l
                LEFT JOIN accounts a ON a.id = l.account_id
                GROUP BY l.account_id, a.type, l.currency
                ORDER BY l.account_id, l.currency
                """, (rs, i) -> {
            BigDecimal debit = rs.getBigDecimal("debit_total").setScale(4, RoundingMode.UNNECESSARY);
            BigDecimal credit = rs.getBigDecimal("credit_total").setScale(4, RoundingMode.UNNECESSARY);
            String accountId = rs.getString("account_id");
            String type = rs.getString("type");
            return new TrialBalanceLine(
                    accountId,
                    type == null ? Accounts.typeOf(accountId) : type,
                    rs.getString("currency"),
                    debit,
                    credit,
                    debit.subtract(credit));
        });

        Map<String, BigDecimal> netByCurrency = new TreeMap<>();
        for (TrialBalanceLine line : lines) {
            netByCurrency.merge(line.getCurrency(), line.getNet(), BigDecimal::add);
        }
        boolean balanced = netByCurrency.values().stream().allMatch(net -> net.compareTo(BigDecimal.ZERO) == 0);
        return new TrialBalanceReport(Instant.now(), lines, netByCurrency, balanced);
    }

    /**
     * The ledger re-checks the caller's arithmetic (targetAmount must equal round4(amount ×
     * fxRate)) rather than trusting the gateway — a mismatch means a bug upstream and must
     * not reach the books.
     */
    private void validateCapture(CapturePostingCommand cmd) {
        if (cmd == null) {
            throw new IllegalArgumentException("capture command is required");
        }
        requirePaymentId(cmd.getPaymentId());
        // a null or blank party id would otherwise book to "payer:null" / "merchant:" accounts
        requireAccountOwner("payerId", cmd.getPayerId(), Accounts.payerWallet(cmd.getPayerId()));
        requireAccountOwner("merchantId", cmd.getMerchantId(), Accounts.merchantPayable(cmd.getMerchantId()));
        Money.requireSupportedCurrency(cmd.getSourceCurrency());
        Money.requireSupportedCurrency(cmd.getTargetCurrency());
        if (cmd.getSourceCurrency().equals(cmd.getTargetCurrency())) {
            throw new IllegalArgumentException("source and target currency must differ");
        }
        if (cmd.getFxQuoteId() == null || cmd.getFxQuoteId().isBlank()) {
            throw new IllegalArgumentException("fxQuoteId is required: a capture must reference a locked quote");
        }
        if (cmd.getFxRate() == null || cmd.getFxRate().signum() <= 0) {
            throw new IllegalArgumentException("fxRate must be positive");
        }
        if (cmd.getAmount() == null || cmd.getAmount().signum() <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        if (cmd.getFeeAmount() == null || cmd.getFeeAmount().signum() < 0) {
            throw new IllegalArgumentException("fee must be >= 0");
        }
        BigDecimal expectedTarget = cmd.getAmount().multiply(cmd.getFxRate()).setScale(4, RoundingMode.HALF_EVEN);
        if (cmd.getTargetAmount() == null || expectedTarget.compareTo(cmd.getTargetAmount()) != 0) {
            throw new IllegalArgumentException("targetAmount " + cmd.getTargetAmount()
                    + " does not equal round4(amount * fxRate) = " + expectedTarget);
        }
    }

    /** Width of journal_entries.payment_id and of every accounts.id / journal_lines.account_id. */
    static final int ID_COLUMN_WIDTH = 64;

    private static void requirePaymentId(String paymentId) {
        if (paymentId == null || paymentId.isBlank() || paymentId.length() > ID_COLUMN_WIDTH) {
            throw new IllegalArgumentException("paymentId must be 1-" + ID_COLUMN_WIDTH + " characters");
        }
    }

    /** Rejects missing owners and owners whose derived account id would not fit the column. */
    private static void requireAccountOwner(String field, String ownerId, String accountId) {
        if (ownerId == null || ownerId.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        if (accountId.length() > ID_COLUMN_WIDTH) {
            throw new IllegalArgumentException(field + " too long for account id " + accountId);
        }
    }

    /**
     * Idempotency lookup: (payment_id, entry_type) identifies a posting uniquely.
     *
     * <p>FOR UPDATE is load-bearing. A Seata AT branch commits locally before its global
     * transaction ends, so a plain SELECT can see an entry that is about to be rolled back.
     * Answering "already posted" from it lets a concurrent capture commit CAPTURED on top of an
     * entry that then disappears. Seata checks the global lock for SELECT ... FOR UPDATE, so this
     * waits until the other transaction has finished and sees its final outcome.
     */
    private Optional<String> findEntry(String paymentId, String entryType) {
        List<String> ids = jdbc.queryForList(
                "SELECT id FROM journal_entries WHERE payment_id = ? AND entry_type = ? FOR UPDATE",
                String.class,
                paymentId,
                entryType);
        return ids.stream().findFirst();
    }

    /** Reloads an entry's legs from the database (used to derive refund reversals). */
    private List<JournalLine> loadLines(String entryId) {
        return jdbc.query(
                "SELECT account_id, currency, direction, amount FROM journal_lines WHERE entry_id = ? ORDER BY id",
                (rs, i) -> new JournalLine(
                        rs.getString("account_id"),
                        rs.getString("currency"),
                        Direction.valueOf(rs.getString("direction")),
                        rs.getBigDecimal("amount")),
                entryId);
    }

    /**
     * Appends the entry header plus its legs in the surrounding transaction. The unique key
     * on (payment_id, entry_type) is the last line of defense against concurrent duplicates:
     * the losing racer returns the winner's entry as already-posted instead of double-booking.
     */
    private PostingResult insertEntry(String paymentId, String entryType, String fxQuoteId, List<JournalLine> lines) {
        String entryId = "ent_" + UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        try {
            jdbc.update(
                    "INSERT INTO journal_entries (id, payment_id, entry_type, fx_quote_id, created_at) VALUES (?,?,?,?,?)",
                    entryId,
                    paymentId,
                    entryType,
                    fxQuoteId,
                    now);
        } catch (DuplicateKeyException raced) {
            return new PostingResult(findEntry(paymentId, entryType).orElseThrow(), true);
        }
        for (JournalLine line : lines) {
            jdbc.update(
                    "INSERT INTO journal_lines (entry_id, account_id, currency, direction, amount, created_at) VALUES (?,?,?,?,?,?)",
                    entryId,
                    line.accountId(),
                    line.currency(),
                    line.direction().name(),
                    line.amount(),
                    now);
        }
        return new PostingResult(entryId, false);
    }

    /** An account a posting touches, with what to create it as if it does not exist yet. */
    private record AccountRef(String id, String type, String ownerRef) {}

    /**
     * Lazily creates ledger accounts on first use — there is no separate onboarding flow. One
     * {@code IN} lookup finds which already exist (in steady state: all of them), so a capture
     * costs one round trip here instead of one COUNT per account; only missing ones are
     * inserted. Plain SELECT, so Seata AT does not image or lock it.
     */
    private void ensureAccounts(List<AccountRef> refs) {
        String placeholders = String.join(",", Collections.nCopies(refs.size(), "?"));
        Set<String> existing = new HashSet<>(jdbc.queryForList(
                "SELECT id FROM accounts WHERE id IN (" + placeholders + ")",
                String.class,
                refs.stream().map(AccountRef::id).toArray()));
        for (AccountRef ref : refs) {
            if (existing.contains(ref.id())) {
                continue;
            }
            try {
                jdbc.update(
                        "INSERT INTO accounts (id, type, owner_ref, created_at) VALUES (?,?,?,?)",
                        ref.id(),
                        ref.type(),
                        ref.ownerRef(),
                        Timestamp.from(Instant.now()));
            } catch (DuplicateKeyException ignored) {
                // concurrent creation (or a collation-equal id) is fine
            }
        }
    }
}
