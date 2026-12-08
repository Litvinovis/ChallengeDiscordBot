package com.discord.challengebot.service;

import com.discord.challengebot.model.Challenge;
import com.discord.challengebot.repository.ChallengeProgressRepository;
import com.discord.challengebot.repository.ChallengeProgressRepository.InactivityState;
import com.discord.challengebot.repository.ChallengeRepository;
import com.discord.challengebot.util.TimeZones;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

@Service
public class ChallengeInactivityService {
    private static final Duration FIRST_WARNING_DELAY = Duration.ofDays(14);
    private static final Duration NEXT_STEP_DELAY = Duration.ofDays(7);

    private final ChallengeRepository challenges;
    private final ChallengeProgressRepository progress;
    private final ChallengeService challengeService;
    private final DiscordService discord;
    private final TransactionTemplate transactions;

    public ChallengeInactivityService(ChallengeRepository challenges, ChallengeProgressRepository progress,
                                     ChallengeService challengeService, DiscordService discord,
                                     PlatformTransactionManager transactionManager) {
        this.challenges = challenges;
        this.progress = progress;
        this.challengeService = challengeService;
        this.discord = discord;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    private enum Stage { FIRST, SECOND, REMOVE }

    // Один экземпляр планировщика не отправляет параллельно одно и то же предупреждение.
    public synchronized void checkChallenge(String id, Instant now) {
        var states = transactions.execute(tx -> {
            if (eligibleChallenge(id, now) == null) return List.<InactivityState>of();
            var members = progress.findInactivityStates(id);
            if (members.isEmpty()) challenges.stopIfEmpty(id);
            return members;
        });
        for (var state : states) {
            Stage stage = dueStage(state, now);
            if (stage == null) continue;
            String message = transactions.execute(tx -> prepareMessage(id, now, state, stage));
            if (message == null) continue;

            // Discord может отвечать секунды. Блокировка строки уже снята и команды прогресса работают.
            if (!discord.sendInactivityNotification(state.userId(), message)) continue;
            transactions.executeWithoutResult(tx -> {
                Challenge challenge = eligibleChallenge(id, now);
                if (challenge == null || !stillCurrent(id, state)) return;
                if (stage == Stage.REMOVE) {
                    // Исключаем только после доставленного уведомления: при ошибке отправки
                    // участник не удалён молча, проверка повторится на следующий день.
                    challengeService.removeParticipant(challenge, state.userId());
                } else {
                    progress.markInactivityWarning(id, state.userId(), stage == Stage.SECOND, now);
                }
            });
        }
    }

    private Challenge eligibleChallenge(String id, Instant now) {
        challenges.lockById(id);
        Challenge challenge = challenges.findById(id).orElse(null);
        if (challenge == null || !challenge.isActive()) return null;
        if (challenge.getEndDate() != null
                && !challenge.getEndDate().isAfter(LocalDateTime.ofInstant(now, TimeZones.MOSCOW))) return null;
        if (challenge.getTargetValue() > 0 && challenge.getCurrentValue() >= challenge.getTargetValue()) return null;
        return challenge;
    }

    private boolean stillCurrent(String id, InactivityState state) {
        return progress.findInactivityState(id, state.userId()).contains(state);
    }

    // Сроки сравниваем по календарным дням Москвы: проверка всегда идёт в 06:45 МСК,
    // и сравнение точных Instant сдвигало стадию на сутки из-за миллисекунд между запусками.
    private static Stage dueStage(InactivityState state, Instant now) {
        LocalDate today = LocalDate.ofInstant(now, TimeZones.MOSCOW);
        if (state.firstWarningAt() == null) {
            LocalDate due = LocalDate.ofInstant(state.inactiveSince(), TimeZones.MOSCOW)
                    .plusDays(FIRST_WARNING_DELAY.toDays());
            return today.isBefore(due) ? null : Stage.FIRST;
        }
        if (state.secondWarningAt() == null) {
            LocalDate due = LocalDate.ofInstant(state.firstWarningAt(), TimeZones.MOSCOW)
                    .plusDays(NEXT_STEP_DELAY.toDays());
            return today.isBefore(due) ? null : Stage.SECOND;
        }
        LocalDate due = LocalDate.ofInstant(state.secondWarningAt(), TimeZones.MOSCOW)
                .plusDays(NEXT_STEP_DELAY.toDays());
        return today.isBefore(due) ? null : Stage.REMOVE;
    }

    private String prepareMessage(String id, Instant now, InactivityState state, Stage stage) {
        Challenge challenge = eligibleChallenge(id, now);
        if (challenge == null || !stillCurrent(id, state)) return null;

        String mention = "<@" + state.userId() + ">";
        String name = challenge.getName();
        return switch (stage) {
            case FIRST -> "⚠️ " + mention + ", вы 2 недели не вносили прогресс в испытание «" + name
                    + "». Необходимо принимать участие и записывать прогресс, иначе вы будете исключены из испытания."
                    + " Через неделю придёт последнее напоминание, ещё через неделю без прогресса — исключение.";
            case SECOND -> "⚠️ " + mention + ", последнее напоминание об испытании «" + name
                    + "»: после первого предупреждения прогресса нет. Внесите прогресс в течение недели,"
                    + " иначе вы будете исключены из испытания.";
            case REMOVE -> {
                boolean lastMember = progress.findInactivityStates(id).size() == 1;
                yield "⛔ " + mention + ", вы исключены из испытания «" + name
                        + "»: после двух напоминаний прогресс не был внесён."
                        + (lastMember ? " Участников не осталось, испытание остановлено." : "");
            }
        };
    }
}
