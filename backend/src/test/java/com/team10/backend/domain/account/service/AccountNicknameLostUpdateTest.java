package com.team10.backend.domain.account.service;

import com.team10.backend.domain.account.dto.req.AccountNicknameUpdateReq;
import com.team10.backend.domain.account.entity.Account;
import com.team10.backend.domain.account.repository.AccountRepository;
import com.team10.backend.domain.account.type.AccountType;
import com.team10.backend.domain.user.entity.User;
import com.team10.backend.domain.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
class AccountNicknameLostUpdateTest {

    @Autowired private AccountService accountService;
    @Autowired private AccountRepository accountRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    private User user;
    private Account account;

    @BeforeEach
    void setUp() {
        user = userRepository.save(User.create(
                "nickname-race@example.com", "password", "테스트", "01000000000", LocalDate.of(1990, 1, 1)));
        Account newAccount = Account.create(user, "031400000003", "옛 별칭", AccountType.DEPOSIT);
        newAccount.deposit(10_000L);
        account = accountRepository.save(newAccount);
    }

    @AfterEach
    void tearDown() {
        accountRepository.deleteById(account.getId());
        userRepository.deleteById(user.getId());
    }

    @Test
    @DisplayName("닉네임을 바꾸는 사이 출금이 끝나도 잔액은 출금된 값으로 남는다")
    void updateNickname_doesNotOverwriteBalance() {
        TransactionTemplate outer = new TransactionTemplate(transactionManager);
        TransactionTemplate inner = new TransactionTemplate(transactionManager);
        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW); // 별도 트랜잭션

        outer.executeWithoutResult(status -> {
            accountService.updateNickname(
                    user.getId(), account.getId(), new AccountNicknameUpdateReq("새 별칭"));

            // (나) 자리
            inner.executeWithoutResult(innerStatus -> {
                Account target = accountRepository.findByIdForUpdate(account.getId()).orElseThrow();
                target.withdraw(7000L);
                // 바꾸기: target에서 7,000원 출금하는 한 줄
            });
        }); // 여기서 바깥이 커밋되고 닉네임 UPDATE가 나감

        Account result = accountRepository.findById(account.getId()).orElseThrow();  // DB에서 최종 결과 읽기
        assertThat(result.getNickname()).isEqualTo("새 별칭");
        assertThat(result.getBalance()).isEqualTo(3000L);
    }
}