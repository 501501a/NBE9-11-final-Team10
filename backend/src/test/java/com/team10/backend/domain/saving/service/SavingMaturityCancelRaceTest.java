package com.team10.backend.domain.saving.service;

import com.team10.backend.domain.account.entity.Account;
import com.team10.backend.domain.account.repository.AccountRepository;
import com.team10.backend.domain.account.service.AccountLockService;
import com.team10.backend.domain.account.type.AccountType;
import com.team10.backend.domain.saving.dto.req.EarlyCancelReq;
import com.team10.backend.domain.saving.entity.Deposit;
import com.team10.backend.domain.saving.entity.SavingProduct;
import com.team10.backend.domain.saving.repository.DepositRepository;
import com.team10.backend.domain.saving.repository.SavingProductRepository;
import com.team10.backend.domain.saving.type.SavingProductType;
import com.team10.backend.domain.transaction.repository.TransactionHistoryRepository;
import com.team10.backend.domain.user.entity.User;
import com.team10.backend.domain.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.dao.CannotAcquireLockException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest
@ActiveProfiles("test")
class SavingMaturityCancelRaceTest {

    private static final long PRINCIPAL = 1_000_000L;
    private static final long INTEREST = 30_000L;

    @Autowired
    private SavingDepositService savingDepositService;
    @Autowired
    private SavingBatchProcessor savingBatchProcessor;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private AccountRepository accountRepository;
    @Autowired
    private SavingProductRepository savingProductRepository;
    @Autowired
    private DepositRepository depositRepository;
    @Autowired
    private TransactionHistoryRepository transactionHistoryRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @MockitoSpyBean
    private AccountLockService accountLockService;

    private User user;
    private Account withdrawAccount;
    private Account savingAccount;
    private SavingProduct product;
    private Deposit deposit;

    @BeforeEach
    void setUp() {
        user = userRepository.save(User.create(
                "maturity-race@example.com", "password", "테스트", "01000000002", LocalDate.of(1990, 1, 1)));
        withdrawAccount = accountRepository.save(
                Account.create(user, "031400000004", "입출금", AccountType.DEPOSIT));
        Account newSavingAccount = Account.create(user, "031400000005", "예금", AccountType.SAVING_DEPOSIT);
        newSavingAccount.deposit(PRINCIPAL);
        savingAccount = accountRepository.save(newSavingAccount);
        product = savingProductRepository.save(SavingProduct.builder()
                .name("테스트 예금").bankName("테스트은행").bankCode("000")
                .type(SavingProductType.DEPOSIT).interestRate(3.0).periodMonth(12)
                .minAmount(10_000L).active(true).build());
        // 만기일을 어제로 둬서 바로 만기 처리 대상이 되게 한다.
        deposit = depositRepository.save(Deposit.create(
                user, product, withdrawAccount, savingAccount,
                PRINCIPAL, 3.0, LocalDate.now().minusDays(1), INTEREST));
    }

    @AfterEach
    void tearDown() {
        // 이 테스트가 만든 데이터만 지운다.
        transactionHistoryRepository.deleteAll(transactionHistoryRepository.findAll().stream()
                .filter(h -> List.of(withdrawAccount.getId(), savingAccount.getId()).contains(h.getAccount().getId()))
                .toList());
        depositRepository.deleteById(deposit.getId());
        accountRepository.deleteAllById(List.of(withdrawAccount.getId(), savingAccount.getId()));
        savingProductRepository.deleteById(product.getId());
        userRepository.deleteById(user.getId());
    }

    @Test
    @DisplayName("만기 처리 도중 중도 해지가 끝나도 돈은 한 번만 지급된다")
    void matureDeposit_whileCancelled_paysOnlyOnce() {
        TransactionTemplate inner = new TransactionTemplate(transactionManager);
        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW); // 별도 트랜잭션

        // 해지도 lockTwoAccounts를 부르므로, 만기 처리가 부른 첫 번째에만 끼어든다.
        AtomicBoolean firstCall = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (firstCall.getAndSet(false)) {
                // 만기 처리가 예금을 잠갔으므로, 해지는 락을 얻지 못해야 한다
                assertThatThrownBy(() ->
                        inner.executeWithoutResult(status ->
                                savingDepositService.cancelSaving(
                                        user.getId(),
                                        deposit.getId(),
                                        new EarlyCancelReq(SavingProductType.DEPOSIT)))
                        ).isInstanceOf(CannotAcquireLockException. class);
            }

            return invocation.callRealMethod(); // 이제 진짜로 계좌를 잠근다
        }).when(accountLockService).lockTwoAccounts(any(), any());

        savingBatchProcessor.matureDeposit(deposit.getId());

        // DB에서 최종 결과 읽기
        Deposit result = depositRepository.findById(deposit.getId()).orElseThrow();
        Long balance = accountRepository.findById(withdrawAccount.getId()).orElseThrow().getBalance();
        long payoutHistories = transactionHistoryRepository.findAll().stream()
                .filter(h -> h.getAccount().getId().equals(withdrawAccount.getId()))
                .count();
        System.out.printf("[만기+해지] 상태 %s, 잔액 %d, 지급 내역 %d건%n",
                result.getStatus(), balance, payoutHistories);

        assertSoftly(softly -> {
            // 돈이 한 번만 지급됐는지 검증하기
            softly.assertThat(payoutHistories).isEqualTo(1);

        });
    }
}
