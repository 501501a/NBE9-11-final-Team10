package com.team10.backend.domain.saving.service;

import com.team10.backend.domain.account.entity.Account;
import com.team10.backend.domain.account.repository.AccountRepository;
import com.team10.backend.domain.account.service.AccountLockService;
import com.team10.backend.domain.account.type.AccountType;
import com.team10.backend.domain.saving.dto.req.EarlyCancelReq;
import com.team10.backend.domain.saving.entity.Installment;
import com.team10.backend.domain.saving.entity.SavingProduct;
import com.team10.backend.domain.saving.repository.InstallmentRepository;
import com.team10.backend.domain.saving.repository.SavingProductRepository;
import com.team10.backend.domain.saving.type.InstallmentStatus;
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
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest
@ActiveProfiles("test")
class InstallmentCancelRaceTest {

    private static final long MONTHLY_AMOUNT = 1_000_000L;

    @Autowired private SavingDepositService savingDepositService;
    @Autowired private SavingBatchProcessor savingBatchProcessor;
    @Autowired private UserRepository userRepository;
    @Autowired private AccountRepository accountRepository;
    @Autowired private SavingProductRepository savingProductRepository;
    @Autowired private InstallmentRepository installmentRepository;
    @Autowired private TransactionHistoryRepository transactionHistoryRepository;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockitoSpyBean private AccountLockService accountLockService;

    private User user;
    private Account withdrawAccount;
    private Account savingAccount;
    private SavingProduct product;
    private Installment installment;

    @BeforeEach
    void setUp() {
        user = userRepository.save(User.create(
                "installment-race@example.com", "password", "테스트", "01000000003", LocalDate.of(1990, 1, 1)));
        Account newWithdrawAccount = Account.create(user, "031400000006", "입출금", AccountType.DEPOSIT);
        newWithdrawAccount.deposit(MONTHLY_AMOUNT); // 다음 달 납입금
        withdrawAccount = accountRepository.save(newWithdrawAccount);
        Account newSavingAccount = Account.create(user, "031400000007", "적금", AccountType.SAVING_INSTALLMENT);
        newSavingAccount.deposit(MONTHLY_AMOUNT); // 가입할 때 낸 1회차 납입금
        savingAccount = accountRepository.save(newSavingAccount);
        product = savingProductRepository.save(SavingProduct.builder()
                .name("테스트 적금").bankName("테스트은행").bankCode("000")
                .type(SavingProductType.INSTALLMENT).interestRate(3.0).periodMonth(12)
                .minAmount(10_000L).active(true).build());
    }

    @AfterEach
    void tearDown() {
        // 이 테스트가 만든 데이터만 지운다.
        transactionHistoryRepository.deleteAll(transactionHistoryRepository.findAll().stream()
                .filter(h -> List.of(withdrawAccount.getId(), savingAccount.getId()).contains(h.getAccount().getId()))
                .toList());
        installmentRepository.deleteById(installment.getId());
        accountRepository.deleteAllById(List.of(withdrawAccount.getId(), savingAccount.getId()));
        savingProductRepository.deleteById(product.getId());
        userRepository.deleteById(user.getId());
    }

    @Test
    @DisplayName("적금 만기 처리 도중 중도 해지가 들어와도 돈은 한 번만 지급된다")
    void matureInstallment_whileCancelled_paysOnlyOnce() {
        saveInstallment(LocalDate.now().minusDays(1), LocalDate.now().plusMonths(1)); // 만기일이 어제
        AtomicBoolean cancelled = cancelJustBeforeAccountLock();

        savingBatchProcessor.matureInstallment(installment.getId());

        printResult("적금 만기+해지");
        assertSoftly(softly -> {
            softly.assertThat(cancelled.get()).as("해지 성공 여부").isFalse();
            softly.assertThat(status()).as("적금 상태").isEqualTo(InstallmentStatus.MATURED);
            softly.assertThat(countWithdrawAccountHistories()).as("지급 내역 수").isEqualTo(1);
        });
    }

    @Test
    @DisplayName("적금 자동 납입 도중 중도 해지가 들어와도 해지된 적금에 납입되지 않는다")
    void processInstallmentPayment_whileCancelled_doesNotPayCancelledInstallment() {
        saveInstallment(LocalDate.now().plusMonths(11), LocalDate.now()); // 납입일이 오늘
        AtomicBoolean cancelled = cancelJustBeforeAccountLock();

        savingBatchProcessor.processInstallmentPayment(installment.getId());

        printResult("적금 납입+해지");
        assertSoftly(softly -> {
            softly.assertThat(cancelled.get()).as("해지 성공 여부").isFalse();
            softly.assertThat(status()).as("적금 상태").isEqualTo(InstallmentStatus.ACTIVE);
            softly.assertThat(countWithdrawAccountHistories()).as("입출금 계좌 내역 수").isEqualTo(1);
            softly.assertThat(balance(savingAccount)).as("적금 계좌 잔액").isEqualTo(MONTHLY_AMOUNT * 2);
        });
    }

    // 배치가 적금 검사를 통과하고 계좌를 잠그기 직전에, 별도 트랜잭션으로 해지를 끼워 넣는다.
    // 반환값은 해지가 성공했는지 여부다. 배치가 적금을 잠갔다면 해지는 락을 얻지 못해 실패한다.
    private AtomicBoolean cancelJustBeforeAccountLock() {
        TransactionTemplate inner = new TransactionTemplate(transactionManager);
        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean firstCall = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (firstCall.getAndSet(false)) {
                try {
                    inner.executeWithoutResult(status -> savingDepositService.cancelSaving(
                            user.getId(), installment.getId(),
                            new EarlyCancelReq(SavingProductType.INSTALLMENT)));
                    cancelled.set(true);
                } catch (CannotAcquireLockException e) {
                    // 배치가 적금을 먼저 잠근 경우
                }
            }
            return invocation.callRealMethod();
        }).when(accountLockService).lockTwoAccounts(any(), any());
        return cancelled;
    }

    private void saveInstallment(LocalDate maturityDate, LocalDate nextPaymentDate) {
        Installment newInstallment = Installment.create(
                user, product, withdrawAccount, savingAccount,
                MONTHLY_AMOUNT, MONTHLY_AMOUNT * 12, 3.0, maturityDate, true);
        ReflectionTestUtils.setField(newInstallment, "nextPaymentDate", nextPaymentDate);
        installment = installmentRepository.save(newInstallment);
    }

    private InstallmentStatus status() {
        return installmentRepository.findById(installment.getId()).orElseThrow().getStatus();
    }

    private Long balance(Account account) {
        return accountRepository.findById(account.getId()).orElseThrow().getBalance();
    }

    private long countWithdrawAccountHistories() {
        return transactionHistoryRepository.findAll().stream()
                .filter(h -> h.getAccount().getId().equals(withdrawAccount.getId()))
                .count();
    }

    private void printResult(String title) {
        System.out.printf("[%s] 상태 %s, 입출금 잔액 %d, 적금 잔액 %d, 입출금 내역 %d건%n",
                title, status(), balance(withdrawAccount), balance(savingAccount), countWithdrawAccountHistories());
    }
}
