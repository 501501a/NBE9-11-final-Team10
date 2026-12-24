package com.team10.backend.domain.saving.service;

import com.team10.backend.domain.account.entity.Account;
import com.team10.backend.domain.account.repository.AccountRepository;
import com.team10.backend.domain.account.service.AccountLockService;
import com.team10.backend.domain.account.type.AccountType;
import com.team10.backend.domain.saving.dto.req.EarlyCancelReq;
import com.team10.backend.domain.saving.entity.Deposit;
import com.team10.backend.domain.saving.entity.Installment;
import com.team10.backend.domain.saving.entity.SavingProduct;
import com.team10.backend.domain.saving.repository.DepositRepository;
import com.team10.backend.domain.saving.repository.InstallmentRepository;
import com.team10.backend.domain.saving.repository.SavingProductRepository;
import com.team10.backend.domain.saving.type.SavingProductType;
import com.team10.backend.domain.transaction.repository.TransactionHistoryRepository;
import com.team10.backend.domain.user.entity.User;
import com.team10.backend.domain.user.repository.UserRepository;
import com.team10.backend.global.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest
@ActiveProfiles("test")
class SavingCancelConcurrencyTest {

    private static final long PRINCIPAL = 1_000_000L;
    private static final long REFUND = 1_001_250L; // 원금 + 중도 해지 이자(1개월, 50%)

    @Autowired private SavingDepositService savingDepositService;
    @Autowired private UserRepository userRepository;
    @Autowired private AccountRepository accountRepository;
    @Autowired private SavingProductRepository savingProductRepository;
    @Autowired private DepositRepository depositRepository;
    @Autowired private InstallmentRepository installmentRepository;
    @Autowired private TransactionHistoryRepository transactionHistoryRepository;
    @MockitoSpyBean private AccountLockService accountLockService;

    private User user;
    private Account withdrawAccount;
    private Account savingAccount;
    private SavingProduct product;
    private Deposit deposit;
    private Installment installment;

    @AfterEach
    void tearDown() {
        // 이 테스트가 만든 데이터만 지운다.
        transactionHistoryRepository.deleteAll(transactionHistoryRepository.findAll().stream()
                .filter(h -> List.of(withdrawAccount.getId(), savingAccount.getId()).contains(h.getAccount().getId()))
                .toList());
        if (deposit != null) {          // 예금을 만들었으면
            depositRepository.deleteById(deposit.getId());          // 예금을 지운다
        }
        if (installment != null) {      // 적금을 만들었으면
            installmentRepository.deleteById(installment.getId());  // 적금을 지운다
        }
        accountRepository.deleteAllById(List.of(withdrawAccount.getId(), savingAccount.getId()));
        savingProductRepository.deleteById(product.getId());
        userRepository.deleteById(user.getId());
    }

    @Test
    @DisplayName("같은 예금을 동시에 두 번 해지해도 환급은 한 번만 된다")
    void cancelDeposit_concurrently_refundsOnlyOnce() throws Exception {
        saveDeposit();

        // 두 요청이 모두 락 직전에 도착할 때까지 기다린다.
        // 락 위치가 바뀌어 한쪽만 도착하면 2초 뒤 그냥 진행한다.
        CountDownLatch bothArrived = new CountDownLatch(2);
        doAnswer(invocation -> {
            bothArrived.countDown();
            bothArrived.await(500, TimeUnit.MILLISECONDS);
            return invocation.callRealMethod();
        }).when(accountLockService).lockTwoAccounts(any(), any());

        List<Boolean> results;
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> a = executor.submit(() -> cancel(deposit.getId(), SavingProductType.DEPOSIT));
            Future<Boolean> b = executor.submit(() -> cancel(deposit.getId(), SavingProductType.DEPOSIT));
            results = List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }

        Long balance = accountRepository.findById(withdrawAccount.getId()).orElseThrow().getBalance();
        long refundHistories = transactionHistoryRepository.findAll().stream()
                .filter(h -> h.getAccount().getId().equals(withdrawAccount.getId()))
                .count();

        assertSoftly(softly -> {
            softly.assertThat(results).as("성공 1, 실패 1").containsExactlyInAnyOrder(true, false);
            softly.assertThat(balance).as("입출금 계좌 잔액").isEqualTo(REFUND);
            softly.assertThat(refundHistories).as("환급 거래 내역 수").isEqualTo(1);
        });
    }


    @Test
    @DisplayName("같은 적금을 동시에 두 번 해지해도 환급은 한 번만 된다")
    void cancelInstallment_concurrently_refundsOnlyOnce() throws Exception {
        saveInstallment();

        // 두 요청이 모두 락 직전에 도착할 때까지 기다린다.
        // 락 위치가 바뀌어 한쪽만 도착하면 0.5초 뒤 그냥 진행한다.
        CountDownLatch bothArrived = new CountDownLatch(2);
        doAnswer(invocation -> {
            bothArrived.countDown();
            bothArrived.await(500, TimeUnit.MILLISECONDS);
            return invocation.callRealMethod();
        }).when(accountLockService).lockTwoAccounts(any(), any());

        List<Boolean> results;
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> a = executor.submit(() -> cancel(installment.getId(), SavingProductType.INSTALLMENT));
            Future<Boolean> b = executor.submit(() -> cancel(installment.getId(), SavingProductType.INSTALLMENT));
            results = List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }

        Long balance = accountRepository.findById(withdrawAccount.getId()).orElseThrow().getBalance();
        long refundHistories = transactionHistoryRepository.findAll().stream()
                .filter(h -> h.getAccount().getId().equals(withdrawAccount.getId()))
                .count();

        assertSoftly(softly -> {
            softly.assertThat(results).as("성공 1, 실패 1").containsExactlyInAnyOrder(true, false);
            softly.assertThat(balance).as("입출금 계좌 잔액").isEqualTo(REFUND);
            softly.assertThat(refundHistories).as("환급 거래 내역 수").isEqualTo(1);
        });
    }

    private boolean cancel(Long savingId, SavingProductType type) {
        try {
            savingDepositService.cancelSaving(
                    user.getId(), savingId, new EarlyCancelReq(type));
            return true;
        } catch (BusinessException e) {
            return false;
        }
    }

    private void saveDeposit() {
        user = userRepository.save(User.create(
                "cancel-race@example.com", "password", "테스트", "01000000000", LocalDate.of(1990, 1, 1)));
        withdrawAccount = accountRepository.save(
                Account.create(user, "031400000001", "입출금", AccountType.DEPOSIT));
        Account newSavingAccount = Account.create(user, "031400000002", "예금", AccountType.SAVING_DEPOSIT);
        newSavingAccount.deposit(PRINCIPAL);
        savingAccount = accountRepository.save(newSavingAccount);
        product = savingProductRepository.save(SavingProduct.builder()
                .name("테스트 예금").bankName("테스트은행").bankCode("000")
                .type(SavingProductType.DEPOSIT).interestRate(3.0).periodMonth(12)
                .minAmount(10_000L).active(true).build());
        deposit = depositRepository.save(Deposit.create(
                user, product, withdrawAccount, savingAccount,
                PRINCIPAL, 3.0, LocalDate.now().plusMonths(12), 30_000L));
        assertThat(deposit.getCreatedAt()).isNotNull();
    }

    private void saveInstallment() {
        user = userRepository.save(User.create(
                "cancel-race@example.com", "password", "테스트", "01000000000", LocalDate.of(1990, 1, 1)));
        withdrawAccount = accountRepository.save(
                Account.create(user, "031400000001", "입출금", AccountType.DEPOSIT));
        Account newSavingAccount = Account.create(user, "031400000002", "적금", AccountType.SAVING_INSTALLMENT);
        newSavingAccount.deposit(PRINCIPAL);
        savingAccount = accountRepository.save(newSavingAccount);
        product = savingProductRepository.save(SavingProduct.builder()
                .name("테스트 적금").bankName("테스트은행").bankCode("000")
                .type(SavingProductType.INSTALLMENT).interestRate(3.0).periodMonth(12)
                .minAmount(10_000L).active(true).build());
        installment = installmentRepository.save(Installment.create(
                user, product, withdrawAccount, savingAccount,
                PRINCIPAL, PRINCIPAL * 12, 3.0, LocalDate.now().plusMonths(12), true));
        assertThat(installment.getCreatedAt()).isNotNull();
    }
}
