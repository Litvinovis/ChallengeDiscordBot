package com.discord.challengebot.service;

import com.discord.challengebot.dto.ChallengeStats;
import com.discord.challengebot.event.ChallengeHalfwayEvent;
import com.discord.challengebot.model.Challenge;
import com.discord.challengebot.model.ChallengeType;
import com.discord.challengebot.repository.ChallengeProgressRepository;
import com.discord.challengebot.repository.ChallengeRepository;
import com.discord.challengebot.repository.ProgressHistoryRepository;
import com.discord.challengebot.util.TimeZones;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Сервис управления испытаниями.
 * Работает напрямую с ChallengeRepository и ChallengeProgressRepository
 * Изменения прогресса идут одной транзакцией, итог испытания пересчитывается в SQL.
 */
@Service
public class ChallengeService implements IChallengeService {
	private static final Logger logger = LoggerFactory.getLogger(ChallengeService.class);

	private final ChallengeRepository challengeRepository;
	private final ChallengeProgressRepository progressRepository;
	private final ParticipantService participantService;
	private final ProgressHistoryRepository progressHistoryRepository;
	private final ApplicationEventPublisher eventPublisher;

	/**
	 * Создаёт сервис управления испытаниями.
	 *
	 * @param challengeRepository      репозиторий испытаний
	 * @param progressRepository       репозиторий прогресса участников
	 * @param participantService       сервис управления участниками
	 * @param progressHistoryRepository репозиторий истории прогресса
	 * @param eventPublisher           публикатор Spring-событий
	 */
	public ChallengeService(ChallengeRepository challengeRepository,
	                        ChallengeProgressRepository progressRepository,
	                        ParticipantService participantService,
	                        ProgressHistoryRepository progressHistoryRepository,
	                        ApplicationEventPublisher eventPublisher) {
		this.challengeRepository = challengeRepository;
		this.progressRepository = progressRepository;
		this.participantService = participantService;
		this.progressHistoryRepository = progressHistoryRepository;
		this.eventPublisher = eventPublisher;
	}

	// ---- вспомогательные методы работы с хранилищем ----

	private void saveChallenge(Challenge challenge) {
		if (challenge == null) return;
		challengeRepository.save(challenge);
	}

	private Challenge findChallenge(String name) {
		if (name == null || name.isBlank()) return null;
		String id = name.toLowerCase().replace(" ", "_");
		// Fallback для legacy-id: поиск по имени через SQL (O(1))
		Challenge challenge = challengeRepository.findById(id)
						.or(() -> challengeRepository.findByName(name))
						.orElse(null);
		// Репозиторий не заполняет прогресс участников, а команды (+прогресс, +прогноз,
		// +участие, +статистика) читают именно его — без этого они всегда видели нули
		if (challenge != null) {
			challenge.setParticipantProgress(loadProgress(challenge));
			challenge.setRemovedParticipants(progressRepository.findRemovedUserIds(challenge.getId()));
		}
		return challenge;
	}

	private Map<String, Long> loadProgress(Challenge challenge) {
		return progressRepository.findByChallengeId(challenge.getId());
	}

    private void checkProgressPeriod(Challenge challenge) {
        if (challengeRepository.hasClosedProgressPeriod(challenge.getId(), challenge.getStartDate(),
                LocalDateTime.now(TimeZones.MOSCOW))) {
            throw new IllegalStateException("Цикл испытания завершён, повторите команду после продления");
        }
    }

	// ---- IChallengeService implementation ----

	/**
	 * {@inheritDoc}
	 */
	@Override
	public Challenge createChallenge(String name, long targetValue, LocalDateTime endDate,
	                                 ChallengeType type, String description, String unit) {
		try {
			logger.info("Создание нового испытания: {}", name);
			if (name == null || name.isBlank() || targetValue <= 0 || endDate == null || type == null) {
				logger.warn("Некорректные параметры создания испытания");
				return null;
			}
			if (findChallenge(name) != null) {
				logger.warn("Испытание '{}' уже существует — создание отменено", name);
				return null;
			}
			var challenge = new Challenge();
			challenge.setId(name.toLowerCase().replace(" ", "_"));
			challenge.setName(name);
			challenge.setTargetValue(targetValue);
			challenge.setCurrentValue(0);
			challenge.setType(type);
			challenge.setStartDate(LocalDateTime.now(TimeZones.MOSCOW));
			challenge.setEndDate(endDate);
			challenge.setActive(true);
			challenge.setDescription(description);
			challenge.setUnit(unit);
			saveChallenge(challenge);
			logger.info("Испытание '{}' успешно создано", name);
			return challenge;
		} catch (Exception e) {
			logger.error("Ошибка при создании испытания: {}", name, e);
			return null;
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Transactional
	@Override
	public Challenge addProgress(Challenge challenge, String userId, String username, long amount) {
		if (challenge == null || userId == null || userId.isBlank() || amount < 0) {
			return challenge;
		}

		challengeRepository.lockById(challenge.getId());
		if (challengeRepository.isInactive(challenge.getId())) {
			throw new IllegalStateException("Испытание уже остановлено, прогресс не внесён");
		}
		checkProgressPeriod(challenge);

		// Ошибки БД намеренно не перехватываются: @Transactional откатит транзакцию
		// целиком, иначе инкремент прогресса зафиксируется без пересчёта итога.
		participantService.registerForChallenge(userId, username != null ? username : userId, challenge.getName());

		// Атомарный инкремент в БД защищает от гонок при одновременных командах
		progressRepository.addAmount(challenge.getId(), userId, amount);
		progressHistoryRepository.insert(challenge.getId(), userId, username, amount);
		challengeRepository.addParticipant(challenge.getId(), userId);
		challengeRepository.refreshCurrentValue(challenge.getId());

		var progress = loadProgress(challenge);
		long newUserProgress = progress.getOrDefault(userId, 0L);
		long previousTotal = challenge.getCurrentValue();
		long totalProgress = progress.values().stream().mapToLong(Long::longValue).sum();

		// Синхронизируем переданный объект для текущей сессии
		challenge.addParticipant(userId);
		challenge.getRemovedParticipants().remove(userId);
		challenge.setCurrentValue(totalProgress);
		challenge.getParticipantProgress().put(userId, newUserProgress);

		// Проверяем пересечение отметки 50%
		long target = challenge.getTargetValue();
		if (target > 0 && previousTotal < target / 2 && totalProgress >= target / 2) {
			try {
				eventPublisher.publishEvent(new ChallengeHalfwayEvent(this, challenge));
			} catch (Exception ex) {
				logger.warn("Не удалось опубликовать событие ChallengeHalfwayEvent: {}", ex.getMessage());
			}
		}

		logger.info("Прогресс добавлен: пользователь={}, испытание={}, добавлено={}, итого={}",
						userId, challenge.getName(), amount, newUserProgress);
		return challenge;
	}

	/**
	 * {@inheritDoc}
	 */
	@Transactional
	@Override
	public Challenge subtractProgress(Challenge challenge, String userId, String username, long amount) {
		if (challenge == null || userId == null || amount <= 0) return challenge;

		challengeRepository.lockById(challenge.getId());
		checkProgressPeriod(challenge);

		// Ошибки БД не перехватываются — см. addProgress
		long removed = progressRepository.subtractAmount(challenge.getId(), userId, amount);
		if (removed > 0) {
			// Без записи в историю графики, +топ-день, прогноз и сравнение недель
			// продолжали учитывать ошибочно внесённый и затем отменённый прогресс
			progressHistoryRepository.insert(challenge.getId(), userId, username, -removed);
		}
		challengeRepository.refreshCurrentValue(challenge.getId());

		var progress = loadProgress(challenge);
		long newUserProgress = progress.getOrDefault(userId, 0L);
		long totalProgress = progress.values().stream().mapToLong(Long::longValue).sum();
		challenge.setCurrentValue(totalProgress);
		challenge.getParticipantProgress().put(userId, newUserProgress);

		logger.info("Прогресс уменьшен: пользователь={}, испытание={}, убрано={}, итого={}",
						userId, challenge.getName(), amount, newUserProgress);
		return challenge;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public Challenge getChallenge(String name) {
		try {
			return findChallenge(name);
		} catch (Exception e) {
			logger.error("Ошибка при получении испытания: {}", name, e);
			return null;
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public List<Challenge> getAllChallenges() {
		try {
			var challenges = challengeRepository.findAll();
			var progressByChallenge = progressRepository.findAllGroupedByChallenge();
			var removedByChallenge = progressRepository.findAllRemovedGroupedByChallenge();
			for (var challenge : challenges) {
				challenge.setParticipantProgress(
								progressByChallenge.getOrDefault(challenge.getId(), new HashMap<>()));
				challenge.setRemovedParticipants(removedByChallenge.get(challenge.getId()));
			}
			return challenges;
		} catch (Exception e) {
			logger.error("Ошибка при получении всех испытаний", e);
			return new ArrayList<>();
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public List<Challenge> getActiveChallenges() {
		try {
			return getAllChallenges().stream()
							.filter(Challenge::isActive)
							.collect(Collectors.toList());
		} catch (Exception e) {
			logger.error("Ошибка при получении активных испытаний", e);
			return new ArrayList<>();
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public ChallengeStats getChallengeStats(Challenge challenge) {
		try {
			if (challenge == null) return null;
			long remaining = Math.max(0, challenge.getTargetValue() - challenge.getCurrentValue());
			double percentage = challenge.getTargetValue() > 0
							? (double) challenge.getCurrentValue() / challenge.getTargetValue() * 100 : 0;
			long daysRemaining = challenge.getEndDate() != null
							? ChronoUnit.DAYS.between(LocalDate.now(TimeZones.MOSCOW), challenge.getEndDate().toLocalDate()) : 0;
			// Исключённые участники не уменьшают норму на человека: считаем только действующих.
			int participantCount = Math.max(challenge.getParticipants().size(), 1);
			double dailyTarget = daysRemaining > 0
							? (double) remaining / participantCount / daysRemaining : 0;
			return new ChallengeStats(challenge.getName(), challenge.getTargetValue(),
							challenge.getCurrentValue(), remaining, percentage, dailyTarget, (int) daysRemaining);
		} catch (Exception e) {
			logger.error("Ошибка при расчёте статистики для испытания: {}",
							challenge != null ? challenge.getName() : "null", e);
			return null;
		}
	}


	/**
	 * {@inheritDoc}
	 */
	@Override
	public List<Challenge> getUserChallenges(String userId) {
		try {
			if (userId == null || userId.isBlank()) return new ArrayList<>();
			// Один запрос вместо запроса на каждое испытание
			var userChallengeIds = progressRepository.findByUserId(userId).keySet();
			return getAllChallenges().stream()
							.filter(ch -> userChallengeIds.contains(ch.getId()))
							.collect(Collectors.toList());
		} catch (Exception e) {
			logger.error("Ошибка при получении испытаний пользователя: {}", userId, e);
			return new ArrayList<>();
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Transactional
	@Override
	public boolean deleteChallenge(String challengeName) {
		logger.info("Удаление испытания: {}", challengeName);
		if (challengeName == null || challengeName.isBlank()) return false;
		String id = challengeName.toLowerCase().replace(" ", "_");
		if (!challengeRepository.existsById(id)) {
			var legacy = challengeRepository.findByName(challengeName);
			if (legacy.isEmpty()) return false;
			id = legacy.get().getId();
		}
		challengeRepository.lockById(id);
		// Ошибки БД не перехватываются: @Transactional откатит удаление целиком,
		// иначе испытание могло остаться без прогресса или прогресс без испытания
		progressRepository.deleteByChallengeId(id);
		progressHistoryRepository.deleteByChallengeId(id);
		challengeRepository.deleteById(id);
		return true;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public Challenge updateChallengeStatus(Challenge challenge, boolean active) {
		if (challenge == null) return null;
		challenge.setActive(active);
		challengeRepository.updateActive(challenge.getId(), active);
		return challenge;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public Challenge updateChallengeTarget(Challenge challenge, long newTarget) {
		if (challenge == null || newTarget <= 0) return challenge;
		challenge.setTargetValue(newTarget);
		challengeRepository.updateTargetValue(challenge.getId(), newTarget);
		return challenge;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public Challenge updateChallengeEndDate(Challenge challenge, LocalDateTime newEndDate) {
		if (challenge == null || newEndDate == null) return challenge;
		challenge.setEndDate(newEndDate);
		challengeRepository.updateEndDate(challenge.getId(), newEndDate);
		return challenge;
	}

	/**
	 * {@inheritDoc}
	 */
	@Transactional
	@Override
	public Challenge setParticipantProgress(Challenge challenge, String userId, long progress) {
		if (challenge == null || userId == null || userId.isBlank() || progress < 0) return challenge;
		challengeRepository.lockById(challenge.getId());
		checkProgressPeriod(challenge);
		long previous = progressRepository.getAmount(challenge.getId(), userId);
		progressRepository.upsert(challenge.getId(), userId, progress);
		if (previous != progress) {
			progressHistoryRepository.recordAdjustment(challenge.getId(), userId, progress - previous);
		}
		challengeRepository.addParticipant(challenge.getId(), userId);
		challengeRepository.refreshCurrentValue(challenge.getId());
		challenge.addParticipant(userId);
		challenge.getRemovedParticipants().remove(userId);
		// Синхронизируем в-памяти для текущей сессии
		challenge.getParticipantProgress().put(userId, progress);
		var allProgress = loadProgress(challenge);
		challenge.setCurrentValue(allProgress.values().stream().mapToLong(Long::longValue).sum());
		return challenge;
	}

	/**
	 * {@inheritDoc}
	 */
	@Transactional
	@Override
	public Challenge removeParticipant(Challenge challenge, String userId) {
		if (challenge == null || userId == null || userId.isBlank()) return challenge;
		challengeRepository.lockById(challenge.getId());
		// Вклад исключённого участника остаётся в сумме испытания и топе — строка помечается, а не удаляется.
		progressRepository.markRemoved(challenge.getId(), userId);
		challengeRepository.removeParticipant(challenge.getId(), userId);
		participantService.removeChallengeRegistration(userId, challenge.getName());
		challengeRepository.refreshCurrentValue(challenge.getId());
		if (challengeRepository.stopIfEmpty(challenge.getId())) challenge.setActive(false);
		challenge.removeParticipant(userId);
		challenge.getRemovedParticipants().add(userId);
		long totalProgress = loadProgress(challenge).values().stream().mapToLong(Long::longValue).sum();
		challenge.setCurrentValue(totalProgress);
		return challenge;
	}

	/**
	 * {@inheritDoc}
	 */
	@Transactional
	@Override
	public Challenge addParticipantWithUsername(Challenge challenge, String userId, String username) {
		if (challenge == null || userId == null || userId.isBlank()) return challenge;
		challengeRepository.lockById(challenge.getId());
		participantService.registerForChallenge(userId,
						username != null ? username : userId, challenge.getName());
		challengeRepository.addParticipant(challenge.getId(), userId);
		challenge.addParticipant(userId);
		// Объект команды мог быть прочитан до параллельного исключения: источником истины остаётся БД.
		progressRepository.ensureParticipant(challenge.getId(), userId);
		challenge.getRemovedParticipants().remove(userId);
		challenge.getParticipantProgress().put(userId, loadProgress(challenge).getOrDefault(userId, 0L));
		return challenge;
	}

	/**
	 * {@inheritDoc}
	 */
	@Transactional
	@Override
	public Challenge addParticipant(Challenge challenge, String userId) {
		return addParticipantWithUsername(challenge, userId, userId);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public List<Map.Entry<String, Long>> getTopParticipants(Challenge challenge, int limit) {
		try {
			if (challenge == null || limit <= 0) return new ArrayList<>();
			var progress = loadProgress(challenge);
			return progress.entrySet().stream()
							.sorted(Map.Entry.<String, Long>comparingByValue().reversed())
							.limit(limit)
							.collect(Collectors.toList());
		} catch (Exception e) {
			logger.error("Ошибка при получении топ участников: {}", challenge != null ? challenge.getName() : "null", e);
			return new ArrayList<>();
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public boolean completeChallenge(Challenge challenge) {
		if (challenge == null || !challengeRepository.markCompleted(challenge.getId(), LocalDateTime.now(TimeZones.MOSCOW))) {
			return false;
		}
		challenge.setActive(false);
		logger.info("Испытание '{}' завершено", challenge.getName());
		return true;
	}
}
