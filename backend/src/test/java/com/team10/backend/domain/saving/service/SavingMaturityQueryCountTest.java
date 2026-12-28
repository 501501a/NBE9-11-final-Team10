package com.team10.backend.domain.saving.service;

import com.team10.backend.domain.account.entity.Account;
import com.team10.backend.domain.account.repository.AccountRepository;
import com.team10.backend.domain.account.type.AccountType;
import com.team10.backend.domain.saving.entity.Deposit;
import com.team10.backend.domain.saving.entity.SavingProduct;
import com.team10.backend.domain.saving.repository.DepositRepository;
import com.team10.backend.domain.saving.repository.SavingProductRepository;
import com.team10.backend.domain.saving.type.DepositStatus;
import com.team10.backend.domain.saving.type.SavingProductType;
import com.team10.backend.domain.transaction.repository.TransactionHistoryRepository;
import com.team10.backend.domain.user.entity.User;
import com.team10.backend.domain.user.repository.UserRepository;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

// Hibernate가 보낸 SQL 수를 세도록 통계를 켠다.
@SpringBootTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
class SavingMaturityQueryCountTest {

    private static final long PRINCIPAL = 1_000_000L;
    private static final long INTEREST = 30_000L;

    @Autowired private SavingDepositService savingDepositService;
    @Autowired private UserRepository userRepository;
    @Autowired private AccountRepository accountRepository;
    @Autowired private SavingProductRepository savingProductRepository;
    @Autowired private DepositRepository depositRepository;
    @Autowired private TransactionHistoryRepository transactionHistoryRepository;
    @Autowired private EntityManagerFactory entityManagerFactory;

    private User user;
    private SavingProduct product;
    private final List<Long> accountIds = new ArrayList<>();
    private final List<Long> depositIds = new ArrayList<>();

    @AfterEach
    void tearDown() {
        // 이 테스트가 만든 데이터만 지운다.
        transactionHistoryRepository.deleteAll(transactionHistoryRepository.findAll().stream()
                .filter(h -> accountIds.contains(h.getAccount().getId()))
                .toList());
        depositRepository.deleteAllById(depositIds);
        accountRepository.deleteAllById(accountIds);
        savingProductRepository.deleteById(product.getId());
        userRepository.deleteById(user.getId());
    }

    @ParameterizedTest(name = "만기 예금 {0}건")
    @ValueSource(ints = {1, 10, 100})
    @DisplayName("만기 처리에 나가는 SQL 수를 센다")
    void matureDueSavings_queryCount(int count) {
        saveMaturedDeposits(count);

        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear(); // 준비하면서 나간 SQL은 빼고, 여기부터 센다.
        long startedAt = System.nanoTime();

        savingDepositService.matureDueSavings();

        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
        long sqlCount = statistics.getPrepareStatementCount();
        System.out.printf("[만기 처리] 예금 %d건, SQL %d번, %dms%n", count, sqlCount, elapsedMs);

        // 실패한 건은 SQL이 덜 나가므로, 모두 만기 처리됐는지 먼저 확인한다.
        assertThat(depositRepository.findAllById(depositIds))
                .hasSize(count)
                .allMatch(d -> d.getStatus() == DepositStatus.MATURED);

        // TODO: sqlCount가 예상한 값과 같은지 검증하기 (count를 써서)
        assertThat(sqlCount).isEqualTo(8 * count + 2);
    }

    private void saveMaturedDeposits(int count) {
        user = userRepository.save(User.create(
                "maturity-count@example.com", "password", "테스트", "01000000001", LocalDate.of(1990, 1, 1)));
        product = savingProductRepository.save(SavingProduct.builder()
                .name("테스트 예금").bankName("테스트은행").bankCode("000")
                .type(SavingProductType.DEPOSIT).interestRate(3.0).periodMonth(12)
                .minAmount(10_000L).active(true).build());

        for (int i = 0; i < count; i++) {
            Account withdrawAccount = accountRepository.save(
                    Account.create(user, "0315%08d".formatted(i * 2), "입출금", AccountType.DEPOSIT));
            Account newSavingAccount = Account.create(
                    user, "0315%08d".formatted(i * 2 + 1), "예금", AccountType.SAVING_DEPOSIT);
            newSavingAccount.deposit(PRINCIPAL);
            Account savingAccount = accountRepository.save(newSavingAccount);
            accountIds.add(withdrawAccount.getId());
            accountIds.add(savingAccount.getId());

            // 만기일을 어제로 둬서 바로 만기 처리 대상이 되게 한다.
            Deposit deposit = depositRepository.save(Deposit.create(
                    user, product, withdrawAccount, savingAccount,
                    PRINCIPAL, 3.0, LocalDate.now().minusDays(1), INTEREST));
            depositIds.add(deposit.getId());
        }
    }
}
