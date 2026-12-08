package anomaly;

/**
 * Часы поля. Это не системное время, а счётчик, который двигает сам мод, и он лежит в файле мира.
 * <p>
 * Почему так, а не {@code System.currentTimeMillis()}:
 * <ul>
 *   <li>аномалии не умирают и не рождаются, пока сервер выключен или стоит на паузе хостинга —
 *       поле не пустеет за неделю простоя;</li>
 *   <li>отладка может ускорить время ({@code /anomaly timescale 3600} — час в секунду), и тогда
 *       жизненный цикл видно за минуты, а не за неделю;</li>
 *   <li>при рестарте время продолжается с сохранённой точки, а не прыгает вперёд.</li>
 * </ul>
 * Шаг часов делает тик поля: он берёт реальное время с прошлого тика, но не больше двух секунд.
 * Пока тиков нет (сервер выключен или стоит на паузе хостинга), поле не старится; длинный простой
 * не сваливается в поле прыжком — от такого прыжка 08.12.2026 разом полегли 431 зона из 445.
 */
public final class AnomalyClock {
	/** Один тик поля — примерно одна секунда поля. */
	public static final long TICK_MS = 1000L;
	/** Потолок одного шага: длинный простой не должен сваливаться в поле одним прыжком. */
	private static final long MAX_STEP_MS = 2000L;
	/** Множитель времени: 1 — как в жизни, 0 — стоит, 3600 — час в секунду. */
	private static double scale = 1.0;
	private static long fieldMs;
	/** Настенное время последнего шага: шаг считается от него, но не больше потолка. */
	private static long lastRealMs;

	private AnomalyClock() {
	}

	/** Время поля на сейчас. Растёт только на {@link #tick()}, не от настенных часов. */
	public static long now() {
		return fieldMs;
	}

	/**
	 * Тик поля (раз в секунду тиков сервера): шаг — реальное время с прошлого тика, но не больше
	 * {@link #MAX_STEP_MS}. Пауза хостинга (тиков нет) добавляет не весь простой, а потолок;
	 * пока интервал между тиками поля укладывается в потолок, поле идёт вровень с реальным временем.
	 */
	public static void tick() {
		long real = System.currentTimeMillis();
		long delta = lastRealMs == 0L ? TICK_MS : Math.max(0L, real - lastRealMs);
		lastRealMs = real;
		fieldMs += (long) (Math.min(delta, MAX_STEP_MS) * scale);
	}

	public static long fieldMs() {
		return fieldMs;
	}

	/** Загрузка из файла мира: счётчик продолжается с сохранённой точки. */
	public static void setFieldMs(long value) {
		fieldMs = value;
		lastRealMs = System.currentTimeMillis();
	}

	public static double scale() {
		return scale;
	}

	public static void setScale(double value) {
		// дельта, накопленная старым множителем, досчитывается до смены
		tick();
		scale = Math.max(0.0, Math.min(100_000.0, value));
	}

	/** Сброс на реальное время: новое поле не должно наследовать отладку другого мира. */
	public static void resetScale() {
		tick();
		scale = 1.0;
	}

	/** Сдвинуть поле во времени вручную (отладка). */
	public static void advance(long deltaMs) {
		tick();
		fieldMs += deltaMs;
	}
}
