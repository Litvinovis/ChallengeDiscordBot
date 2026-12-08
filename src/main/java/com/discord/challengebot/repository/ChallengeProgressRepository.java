package com.discord.challengebot.repository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Repository
public class ChallengeProgressRepository {

	private static final Logger log = LoggerFactory.getLogger(ChallengeProgressRepository.class);

	private final JdbcTemplate jdbc;

	public ChallengeProgressRepository(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Повторная регистрация активного участника не обнуляет результат и не продлевает срок неактивности.
	 * Исключённый участник возвращается с прежним результатом и новым сроком.
	 */
	public void ensureParticipant(String challengeId, String userId) {
		jdbc.update("INSERT INTO challenge_progress (challenge_id, user_id, progress) VALUES (?, ?, 0) " +
				"ON CONFLICT (challenge_id, user_id) DO UPDATE SET " +
				"removed_at = NULL, joined_at = NOW(), last_progress_at = NULL, " +
				"first_inactivity_warning_at = NULL, second_inactivity_warning_at = NULL " +
				"WHERE challenge_progress.removed_at IS NOT NULL", challengeId, userId);
	}

    public long getAmount(String challengeId, String userId) {
        return jdbc.queryForObject("""
                SELECT COALESCE((SELECT progress FROM challenge_progress WHERE challenge_id = ? AND user_id = ?), 0)
                """, Long.class, challengeId, userId);
    }

	public void upsert(String challengeId, String userId, long progress) {
		jdbc.update(
						"INSERT INTO challenge_progress (challenge_id, user_id, progress, last_progress_at) VALUES (?, ?, ?, CASE WHEN ? > 0 THEN NOW() END) " +
                        "ON CONFLICT (challenge_id, user_id) DO UPDATE SET " +
                        "last_progress_at = CASE WHEN challenge_progress.removed_at IS NOT NULL THEN NULL " +
                        "WHEN EXCLUDED.progress > challenge_progress.progress THEN NOW() ELSE challenge_progress.last_progress_at END, " +
                        "first_inactivity_warning_at = CASE WHEN challenge_progress.removed_at IS NOT NULL OR EXCLUDED.progress > challenge_progress.progress THEN NULL ELSE challenge_progress.first_inactivity_warning_at END, " +
                        "second_inactivity_warning_at = CASE WHEN challenge_progress.removed_at IS NOT NULL OR EXCLUDED.progress > challenge_progress.progress THEN NULL ELSE challenge_progress.second_inactivity_warning_at END, " +
                        "joined_at = CASE WHEN challenge_progress.removed_at IS NOT NULL THEN NOW() ELSE challenge_progress.joined_at END, " +
                        "removed_at = NULL, " +
                        "progress = EXCLUDED.progress",
						challengeId, userId, progress, progress);
	}

	/** Атомарно прибавляет amount к прогрессу участника (защита от гонок при одновременных командах). */
	public void addAmount(String challengeId, String userId, long amount) {
		jdbc.update(
						"INSERT INTO challenge_progress (challenge_id, user_id, progress, last_progress_at) VALUES (?, ?, ?, CASE WHEN ? > 0 THEN NOW() END) " +
                        "ON CONFLICT (challenge_id, user_id) DO UPDATE SET progress = challenge_progress.progress + EXCLUDED.progress, " +
                        "last_progress_at = CASE WHEN EXCLUDED.progress > 0 THEN NOW() ELSE challenge_progress.last_progress_at END, " +
                        "first_inactivity_warning_at = CASE WHEN EXCLUDED.progress > 0 THEN NULL ELSE challenge_progress.first_inactivity_warning_at END, " +
                        "second_inactivity_warning_at = CASE WHEN EXCLUDED.progress > 0 THEN NULL ELSE challenge_progress.second_inactivity_warning_at END, " +
                        // Положительный прогресс возвращает исключённого участника в испытание.
                        "removed_at = CASE WHEN EXCLUDED.progress > 0 THEN NULL ELSE challenge_progress.removed_at END",
						challengeId, userId, amount, amount);
	}

	/**
	 * Атомарно вычитает amount из прогресса участника, не опускаясь ниже нуля.
	 * Строка не создаётся, если участник ещё ничего не вносил.
	 *
	 * @return фактически вычтенное значение (меньше amount, если прогресса не хватило)
	 */
	public long subtractAmount(String challengeId, String userId, long amount) {
		List<Long> removed = jdbc.query(
						"UPDATE challenge_progress cp SET progress = GREATEST(0, cp.progress - ?) " +
										"FROM (SELECT progress FROM challenge_progress WHERE challenge_id = ? AND user_id = ? FOR UPDATE) old " +
										"WHERE cp.challenge_id = ? AND cp.user_id = ? " +
										"RETURNING old.progress - cp.progress",
						(rs, rowNum) -> rs.getLong(1),
						amount, challengeId, userId, challengeId, userId);
		return removed.isEmpty() ? 0L : removed.getFirst();
	}

	/** Прогресс всех участников по всем испытаниям одним запросом: challengeId -> (userId -> progress). */
	public Map<String, Map<String, Long>> findAllGroupedByChallenge() {
		Map<String, Map<String, Long>> result = new HashMap<>();
		jdbc.query(
						"SELECT challenge_id, user_id, progress FROM challenge_progress",
						(RowCallbackHandler) rs -> result
										.computeIfAbsent(rs.getString("challenge_id"), k -> new HashMap<>())
										.put(rs.getString("user_id"), rs.getLong("progress")));
		return result;
	}

	public Map<String, Long> findByChallengeId(String challengeId) {
		Map<String, Long> result = new HashMap<>();
		jdbc.query(
						"SELECT user_id, progress FROM challenge_progress WHERE challenge_id = ?",
						(RowCallbackHandler) rs -> result.put(rs.getString("user_id"), rs.getLong("progress")),
						challengeId);
		return result;
	}

	/** Испытания, где пользователь состоит участником: исключённые не показываем в «+мои». */
	public Map<String, Long> findByUserId(String userId) {
		Map<String, Long> result = new HashMap<>();
		jdbc.query(
						"SELECT challenge_id, progress FROM challenge_progress WHERE user_id = ? AND removed_at IS NULL",
						(RowCallbackHandler) rs -> result.put(rs.getString("challenge_id"), rs.getLong("progress")),
						userId);
		return result;
	}

    public record InactivityState(String userId, Instant inactiveSince, Instant firstWarningAt, Instant secondWarningAt) {}

    private static final String INACTIVITY_QUERY = """
            SELECT user_id, COALESCE(last_progress_at, joined_at) AS inactive_since,
                   first_inactivity_warning_at, second_inactivity_warning_at
            FROM challenge_progress WHERE challenge_id = ? AND removed_at IS NULL
            """;

    public List<InactivityState> findInactivityStates(String challengeId) {
        return jdbc.query(INACTIVITY_QUERY + " ORDER BY user_id", this::mapInactivity, challengeId);
    }

    public List<InactivityState> findInactivityState(String challengeId, String userId) {
        return jdbc.query(INACTIVITY_QUERY + " AND user_id = ?", this::mapInactivity, challengeId, userId);
    }

    private InactivityState mapInactivity(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new InactivityState(rs.getString("user_id"), rs.getTimestamp("inactive_since").toInstant(),
                instant(rs.getTimestamp("first_inactivity_warning_at")), instant(rs.getTimestamp("second_inactivity_warning_at")));
    }

    public void markInactivityWarning(String challengeId, String userId, boolean second, Instant sentAt) {
        // Имя колонки выбирается только из двух констант, пользовательские данные идут параметрами.
        String column = second ? "second_inactivity_warning_at" : "first_inactivity_warning_at";
        jdbc.update("UPDATE challenge_progress SET " + column + " = ? WHERE challenge_id = ? AND user_id = ?",
                Timestamp.from(sentAt), challengeId, userId);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

	/** Исключение помечает строку, а не удаляет: вклад участника остаётся в сумме испытания. */
	public void markRemoved(String challengeId, String userId) {
		jdbc.update("UPDATE challenge_progress SET removed_at = NOW() WHERE challenge_id = ? AND user_id = ?",
						challengeId, userId);
	}

	public java.util.Set<String> findRemovedUserIds(String challengeId) {
		return new java.util.LinkedHashSet<>(jdbc.queryForList(
						"SELECT user_id FROM challenge_progress WHERE challenge_id = ? AND removed_at IS NOT NULL",
						String.class, challengeId));
	}

	public Map<String, java.util.Set<String>> findAllRemovedGroupedByChallenge() {
		Map<String, java.util.Set<String>> result = new HashMap<>();
		jdbc.query(
						"SELECT challenge_id, user_id FROM challenge_progress WHERE removed_at IS NOT NULL",
						(RowCallbackHandler) rs -> result
										.computeIfAbsent(rs.getString("challenge_id"), k -> new java.util.LinkedHashSet<>())
										.add(rs.getString("user_id")));
		return result;
	}

    public void resetForRenewal(String challengeId, Instant start) {
        // Вклад исключённых относился к завершённому циклу (он сохранён в архиве); в новый цикл они не переходят.
        jdbc.update("DELETE FROM challenge_progress WHERE challenge_id = ? AND removed_at IS NOT NULL", challengeId);
        jdbc.update("""
                UPDATE challenge_progress
                SET progress = 0, joined_at = ?, last_progress_at = NULL,
                    first_inactivity_warning_at = NULL, second_inactivity_warning_at = NULL
                WHERE challenge_id = ?
                """, Timestamp.from(start), challengeId);
    }

	public void deleteByChallengeId(String challengeId) {
		jdbc.update("DELETE FROM challenge_progress WHERE challenge_id = ?", challengeId);
	}

	public boolean existsByChallengeId(String challengeId) {
		Integer count = jdbc.queryForObject(
						"SELECT COUNT(*) FROM challenge_progress WHERE challenge_id = ?", Integer.class, challengeId);
		return count != null && count > 0;
	}
}
