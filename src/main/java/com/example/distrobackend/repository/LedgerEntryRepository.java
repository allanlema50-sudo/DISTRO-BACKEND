package com.example.distrobackend.repository;

import com.example.distrobackend.Domain.entity.LedgerEntry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, UUID> {

    @Query(value = """
            select coalesce(sum(case when e.direction = 'CREDIT' then e.amount else -e.amount end), 0)
            from ledger_entries e
            join ledger_accounts a on a.id = e.account_id
            where a.account_type = 'ORGANIZATION_PAYABLE'
              and a.organization_id = :organizationId
              and a.currency = :currency
            """, nativeQuery = true)
    BigDecimal organizationPayableBalance(@Param("organizationId") UUID organizationId,
                                          @Param("currency") String currency);

    @Query(value = """
            select a.account_type as accountType,
                   o.type as organizationType,
                   coalesce(sum(case when e.direction = 'CREDIT' then e.amount else -e.amount end), 0) as balance
            from ledger_entries e
            join ledger_accounts a on a.id = e.account_id
            left join organizations o on o.id = a.organization_id
            where a.currency = :currency
              and a.account_type in ('ORGANIZATION_PAYABLE', 'PLATFORM_REVENUE', 'PLATFORM_CLEARING', 'PROVIDER_CLEARING')
            group by a.account_type, o.type
            """, nativeQuery = true)
    List<AccountBalanceRow> balancesByType(@Param("currency") String currency);

    /**
     * Supplier credit and MyDistro commission on checkout journals for one organization.
     * Both sums stay on the journal that credited that organization's payable.
     */
    @Query(value = """
            select coalesce(sum(case
                       when a.account_type = 'ORGANIZATION_PAYABLE' and e.direction = 'CREDIT' then e.amount
                       when a.account_type = 'ORGANIZATION_PAYABLE' and e.direction = 'DEBIT' then -e.amount
                       else 0 end), 0) as payable,
                   coalesce(sum(case
                       when a.account_type = 'PLATFORM_REVENUE' and e.direction = 'CREDIT' then e.amount
                       when a.account_type = 'PLATFORM_REVENUE' and e.direction = 'DEBIT' then -e.amount
                       else 0 end), 0) as commission
            from ledger_entries e
            join ledger_accounts a on a.id = e.account_id
            where e.journal_id in (
                select pe.journal_id
                from ledger_entries pe
                join ledger_accounts pa on pa.id = pe.account_id
                join ledger_journals j on j.id = pe.journal_id
                where j.source_type = 'CHECKOUT_ALLOCATION'
                  and j.event_type = 'PAYMENT_CAPTURED'
                  and pa.account_type = 'ORGANIZATION_PAYABLE'
                  and pa.organization_id = :organizationId
                  and pe.direction = 'CREDIT'
            )
            """, nativeQuery = true)
    CheckoutShareRow checkoutShare(@Param("organizationId") UUID organizationId);

    interface AccountBalanceRow {
        String getAccountType();
        String getOrganizationType();
        BigDecimal getBalance();
    }

    interface CheckoutShareRow {
        BigDecimal getPayable();
        BigDecimal getCommission();
    }

    /** Accrued platform fees per organization, read from the posted journals. */
    @Query(value = """
            select a.organization_id as organizationId,
                   o.name as organizationName,
                   e.currency as currency,
                   count(distinct j.id) as feeCount,
                   sum(e.amount) as totalFees
            from ledger_entries e
            join ledger_accounts a on a.id = e.account_id
            join ledger_journals j on j.id = e.journal_id
            join organizations o on o.id = a.organization_id
            where a.account_type = 'PLATFORM_FEE_RECEIVABLE'
              and e.direction = 'DEBIT'
              and j.event_type = 'PLATFORM_FEE_ACCRUED'
              and j.created_at >= :fromInclusive
              and j.created_at < :toExclusive
              and (cast(:currency as varchar) is null or e.currency = cast(:currency as varchar))
            group by a.organization_id, o.name, e.currency
            order by sum(e.amount) desc, o.name asc
            """, nativeQuery = true)
    List<PlatformFeeTotalRow> platformFeeTotals(@Param("fromInclusive") OffsetDateTime fromInclusive,
                                                @Param("toExclusive") OffsetDateTime toExclusive,
                                                @Param("currency") String currency);

    interface PlatformFeeTotalRow {
        UUID getOrganizationId();
        String getOrganizationName();
        String getCurrency();
        Long getFeeCount();
        BigDecimal getTotalFees();
    }
}
