import Foundation
import HealthKit
import os.log

/// One JSON message on the mirrored session; matches `WatchWorkoutMessage` in the iOS app.
struct WatchWorkoutMessage: Codable {
    /// The Phoenix workout the message belongs to. Every message carries it.
    var workoutId: Int64?
    /// Watch → iPhone: recording began, then heart-rate samples and when they were measured.
    var started: Bool?
    var heartRate: Double?
    var timeMs: Int64?
    /// iPhone → watch: end the workout.
    var end: Bool?
}

@MainActor
final class WorkoutManager: NSObject, ObservableObject {
    static let shared = WorkoutManager()

    /// A workout Phoenix never ended (iPhone killed or out of range, `end` lost) stops after this long.
    static let maximumDuration: TimeInterval = 3 * 60 * 60

    private static let workoutIdKey = "PhoenixWorkoutId"

    @Published private(set) var heartRate: Double?
    @Published private(set) var startDate: Date?
    @Published private(set) var isRunning = false
    @Published private(set) var isEnding = false

    private let logger = Logger(subsystem: "com.devil.phoenixproject.watch", category: "Workout")
    private let healthStore = HKHealthStore()
    /// The Phoenix workout being started or recorded.
    private var workoutId: Int64?
    private var session: HKWorkoutSession?
    private var builder: HKLiveWorkoutBuilder?
    private var isStarting = false
    /// Set when the workout must stop while it is still starting; startup checks it after every await.
    private var stopRequested = false
    private var isFinishing = false
    /// The next Phoenix workout, launched while the current one was still running.
    private var pendingWorkoutId: Int64?
    private var durationCap: Task<Void, Never>?

    nonisolated private static let heartRateType = HKQuantityType(.heartRate)
    nonisolated private static let activeEnergyType = HKQuantityType(.activeEnergyBurned)

    func requestAuthorization() async {
        do {
            try await healthStore.requestAuthorization(
                toShare: [HKQuantityType.workoutType(), Self.heartRateType, Self.activeEnergyType],
                read: [Self.heartRateType, Self.activeEnergyType]
            )
        } catch {
            logger.error("HealthKit authorization failed: \(error.localizedDescription)")
        }
    }

    /// Phoenix launches the watch app once per workout, with that workout's id in `lapLength`.
    /// A launch for another workout while one runs ends the current one, then starts the new one.
    func start(_ configuration: HKWorkoutConfiguration) async {
        guard let id = configuration.lapLength.flatMap({ Int64(exactly: $0.doubleValue(for: .meter()).rounded()) }) else {
            logger.error("Launched without a Phoenix workout id; not starting")
            return
        }
        logger.info("Launched for Phoenix workout \(id)")
        if id == workoutId || id == pendingWorkoutId { return }
        if isStarting || session != nil {
            pendingWorkoutId = id
            end()
            return
        }
        await run(id)
    }

    /// Ends the workout: it stops and saves once recording, or is abandoned while still starting.
    func end() {
        if isStarting {
            stopRequested = true
            return
        }
        guard let session, !isEnding else { return }
        isEnding = true
        logger.info("Ending workout session")
        session.stopActivity(with: .now)
    }

    /// watchOS relaunched the app during a workout (for example after a crash). Recover it so it still saves.
    func recover() {
        healthStore.recoverActiveWorkoutSession { session, error in
            Task { @MainActor in
                guard let session else {
                    if let error { self.logger.error("Workout recovery failed: \(error.localizedDescription)") }
                    return
                }
                await self.adopt(recovered: session)
            }
        }
    }

    private func run(_ id: Int64) async {
        workoutId = id
        isStarting = true
        stopRequested = false
        await requestAuthorization()
        if stopRequested { return await abandonStart() }

        let configuration = HKWorkoutConfiguration()
        configuration.activityType = .traditionalStrengthTraining
        configuration.locationType = .indoor
        let session: HKWorkoutSession
        do {
            session = try HKWorkoutSession(healthStore: healthStore, configuration: configuration)
        } catch {
            logger.error("Workout session failed to start: \(error.localizedDescription)")
            return await abandonStart()
        }
        let builder = session.associatedWorkoutBuilder()
        builder.dataSource = HKLiveWorkoutDataSource(healthStore: healthStore, workoutConfiguration: configuration)
        session.delegate = self
        builder.delegate = self
        self.session = session
        self.builder = builder
        do {
            try await session.startMirroringToCompanionDevice()
        } catch {
            logger.error("Mirroring to iPhone failed: \(error.localizedDescription)")
        }
        // Collection has not begun, so nothing would be saved: discard.
        if stopRequested { return await abandonStart() }

        let startDate = Date()
        session.startActivity(with: startDate)
        do {
            try await builder.beginCollection(at: startDate)
        } catch {
            logger.error("Workout collection failed to start: \(error.localizedDescription)")
            return await abandonStart()
        }
        isStarting = false
        UserDefaults.standard.set(NSNumber(value: id), forKey: Self.workoutIdKey)
        becomeRunning(session, startedAt: startDate)
        logger.info("Workout session started for Phoenix workout \(id)")
        if stopRequested {
            // Stopped while starting, but recording: end cleanly so it saves.
            end()
        }
        await send(WatchWorkoutMessage(workoutId: id, started: true), over: session)
    }

    private func adopt(recovered session: HKWorkoutSession) async {
        guard !isStarting, self.session == nil else {
            logger.error("Recovered a workout while another is active; discarding it")
            session.end()
            return
        }
        let builder = session.associatedWorkoutBuilder()
        if builder.dataSource == nil {
            builder.dataSource = HKLiveWorkoutDataSource(healthStore: healthStore, workoutConfiguration: session.workoutConfiguration)
        }
        session.delegate = self
        builder.delegate = self
        self.session = session
        self.builder = builder
        workoutId = (UserDefaults.standard.object(forKey: Self.workoutIdKey) as? NSNumber)?.int64Value
        becomeRunning(session, startedAt: builder.startDate ?? session.startDate ?? .now)
        logger.info("Recovered workout session")
        try? await session.startMirroringToCompanionDevice()
        // Tells Phoenix which workout this is; it ends the workout if it already finished it.
        await send(WatchWorkoutMessage(workoutId: workoutId, started: true), over: session)
    }

    private func becomeRunning(_ session: HKWorkoutSession, startedAt start: Date) {
        startDate = start
        heartRate = nil
        isRunning = true
        let remaining = max(0, Self.maximumDuration - Date().timeIntervalSince(start))
        durationCap?.cancel()
        durationCap = Task { [weak self] in
            try? await Task.sleep(for: .seconds(remaining))
            guard !Task.isCancelled, let self, self.session === session else { return }
            self.logger.info("Workout reached the 3 hour limit; ending")
            self.end()
        }
    }

    private func abandonStart() async {
        logger.info("Start of Phoenix workout \(self.workoutId ?? 0) abandoned before recording")
        // A session that never started cannot end; it is simply released.
        if let session, session.state != .notStarted { session.end() }
        reset()
        await startPending()
    }

    private func finish(_ session: HKWorkoutSession, at date: Date) async {
        guard session === self.session, !isStarting, let builder, !isFinishing else { return }
        isFinishing = true
        isEnding = true
        var saved = false
        do {
            try await builder.endCollection(at: date)
            saved = try await builder.finishWorkout() != nil
        } catch {
            logger.error("Workout save failed: \(error.localizedDescription)")
        }
        logger.info("Workout \(self.workoutId ?? 0) saved: \(saved)")
        session.end()
        reset()
        await startPending()
    }

    private func startPending() async {
        guard let id = pendingWorkoutId else { return }
        pendingWorkoutId = nil
        await run(id)
    }

    private func reset() {
        durationCap?.cancel()
        durationCap = nil
        UserDefaults.standard.removeObject(forKey: Self.workoutIdKey)
        workoutId = nil
        session = nil
        builder = nil
        startDate = nil
        heartRate = nil
        isRunning = false
        isEnding = false
        isStarting = false
        stopRequested = false
        isFinishing = false
    }

    private func failed(_ session: HKWorkoutSession) async {
        guard session === self.session else { return }
        if isStarting {
            stopRequested = true
        } else {
            await finish(session, at: .now)
        }
    }

    private func receive(_ messages: [WatchWorkoutMessage], from session: HKWorkoutSession) {
        guard session === self.session, let workoutId else { return }
        // An end for another workout is stale: this one is Phoenix's current or has its own end coming.
        if messages.contains(where: { $0.end == true && $0.workoutId == workoutId }) {
            logger.info("iPhone ended the workout")
            end()
        }
    }

    private func send(_ message: WatchWorkoutMessage, over session: HKWorkoutSession) async {
        guard let data = try? JSONEncoder().encode(message) else { return }
        do {
            try await session.sendToRemoteWorkoutSession(data: data)
        } catch {
            logger.error("Message to iPhone failed: \(error.localizedDescription)")
        }
    }

    private func didCollect(heartRate bpm: Double, at date: Date, from builder: HKLiveWorkoutBuilder) async {
        guard builder === self.builder, isRunning, let session else { return }
        heartRate = bpm
        logger.debug("Heart rate \(bpm, privacy: .private)")
        await send(WatchWorkoutMessage(workoutId: workoutId, heartRate: bpm, timeMs: date.epochMs), over: session)
    }
}

extension WorkoutManager: HKWorkoutSessionDelegate {
    nonisolated func workoutSession(
        _ workoutSession: HKWorkoutSession,
        didChangeTo toState: HKWorkoutSessionState,
        from fromState: HKWorkoutSessionState,
        date: Date
    ) {
        guard toState == .stopped else { return }
        Task { @MainActor in
            await finish(workoutSession, at: date)
        }
    }

    nonisolated func workoutSession(_ workoutSession: HKWorkoutSession, didFailWithError error: Error) {
        Task { @MainActor in
            logger.error("Workout session failed: \(error.localizedDescription)")
            await failed(workoutSession)
        }
    }

    nonisolated func workoutSession(
        _ workoutSession: HKWorkoutSession,
        didReceiveDataFromRemoteWorkoutSession data: [Data]
    ) {
        let messages = data.compactMap { try? JSONDecoder().decode(WatchWorkoutMessage.self, from: $0) }
        Task { @MainActor in
            receive(messages, from: workoutSession)
        }
    }
}

extension WorkoutManager: HKLiveWorkoutBuilderDelegate {
    nonisolated func workoutBuilder(_ workoutBuilder: HKLiveWorkoutBuilder, didCollectDataOf collectedTypes: Set<HKSampleType>) {
        guard collectedTypes.contains(Self.heartRateType),
              let statistics = workoutBuilder.statistics(for: Self.heartRateType),
              let bpm = statistics.mostRecentQuantity()?.doubleValue(for: .count().unitDivided(by: .minute())),
              let measuredAt = statistics.mostRecentQuantityDateInterval()?.end
        else { return }
        Task { @MainActor in
            await didCollect(heartRate: bpm, at: measuredAt, from: workoutBuilder)
        }
    }

    nonisolated func workoutBuilderDidCollectEvent(_ workoutBuilder: HKLiveWorkoutBuilder) {}
}

private extension Date {
    var epochMs: Int64 { Int64((timeIntervalSince1970 * 1000).rounded()) }
}
