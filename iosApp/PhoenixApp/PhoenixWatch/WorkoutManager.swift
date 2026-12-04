import Foundation
import HealthKit
import os.log

/// One JSON message on the mirrored session; matches `WatchWorkoutMessage` in the iOS app.
struct WatchWorkoutMessage: Codable {
    /// Watch → iPhone: a heart-rate sample and when it was measured.
    var heartRate: Double?
    var timeMs: Int64?
    /// Watch → iPhone: how the workout ended, with the session's start and end.
    var saved: Bool?
    var startMs: Int64?
    var endMs: Int64?
    /// iPhone → watch: end the workout, or keep it running.
    var end: Bool?
    var active: Bool?
}

@MainActor
final class WorkoutManager: NSObject, ObservableObject {
    static let shared = WorkoutManager()

    /// With no message from Phoenix for this long (it sends one every minute), the watch ends the workout itself.
    static let phoneSilenceLimit: Duration = .seconds(10 * 60)

    @Published private(set) var heartRate: Double?
    @Published private(set) var startDate: Date?
    @Published private(set) var isRunning = false
    @Published private(set) var isEnding = false

    private let logger = Logger(subsystem: "com.devil.phoenixproject.watch", category: "Workout")
    private let healthStore = HKHealthStore()
    private var session: HKWorkoutSession?
    private var builder: HKLiveWorkoutBuilder?
    private var pendingConfiguration: HKWorkoutConfiguration?
    private var isStarting = false
    private var isFinishing = false
    private var lastPhoneContact = ContinuousClock.now
    private var silenceWatch: Task<Void, Never>?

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

    /// Phoenix launches the watch app once per workout, so a launch while a workout runs means a new Phoenix
    /// workout: the current one ends and saves, then the new one starts.
    func start(_ configuration: HKWorkoutConfiguration) async {
        if isStarting || session != nil {
            pendingConfiguration = configuration
            if !isStarting { end() }
            return
        }
        isStarting = true
        await requestAuthorization()
        do {
            let session = try HKWorkoutSession(healthStore: healthStore, configuration: configuration)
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
            let startDate = Date()
            session.startActivity(with: startDate)
            try await builder.beginCollection(at: startDate)
            self.startDate = startDate
            heartRate = nil
            isRunning = true
            lastPhoneContact = .now
            watchPhoneSilence(of: session)
            logger.info("Workout session started")
        } catch {
            logger.error("Workout session failed to start: \(error.localizedDescription)")
            session?.end()
            reset()
        }
        isStarting = false
        guard let pending = pendingConfiguration else { return }
        if session != nil {
            end()
        } else {
            pendingConfiguration = nil
            await start(pending)
        }
    }

    func end() {
        guard let session, !isEnding else { return }
        isEnding = true
        logger.info("Ending workout session")
        session.stopActivity(with: .now)
    }

    private func finish(_ session: HKWorkoutSession, at date: Date) async {
        guard session === self.session, let builder, !isFinishing else { return }
        isFinishing = true
        isEnding = true
        let startedAt = startDate ?? session.startDate ?? date
        var saved = false
        do {
            try await builder.endCollection(at: date)
            saved = try await builder.finishWorkout() != nil
        } catch {
            logger.error("Workout save failed: \(error.localizedDescription)")
        }
        logger.info("Workout saved: \(saved)")
        await send(WatchWorkoutMessage(saved: saved, startMs: startedAt.epochMs, endMs: date.epochMs), over: session)
        session.end()
        reset()
        if let pending = pendingConfiguration {
            pendingConfiguration = nil
            await start(pending)
        }
    }

    private func reset() {
        silenceWatch?.cancel()
        silenceWatch = nil
        session = nil
        builder = nil
        startDate = nil
        heartRate = nil
        isRunning = false
        isEnding = false
        isFinishing = false
    }

    /// Ends the workout when Phoenix has gone quiet: out of range, killed, or its end message was lost.
    private func watchPhoneSilence(of session: HKWorkoutSession) {
        silenceWatch?.cancel()
        silenceWatch = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(30))
                guard let self, self.session === session else { return }
                if ContinuousClock.now - self.lastPhoneContact > Self.phoneSilenceLimit {
                    self.logger.info("No message from iPhone for 10 minutes; ending workout session")
                    self.end()
                    return
                }
            }
        }
    }

    private func receive(_ messages: [WatchWorkoutMessage], from session: HKWorkoutSession) {
        guard session === self.session, !messages.isEmpty else { return }
        lastPhoneContact = .now
        if messages.contains(where: { $0.end == true }) {
            logger.info("iPhone requested end")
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
        guard builder === self.builder, let session else { return }
        heartRate = bpm
        logger.debug("Heart rate \(bpm, privacy: .private)")
        await send(WatchWorkoutMessage(heartRate: bpm, timeMs: date.epochMs), over: session)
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
            await finish(workoutSession, at: .now)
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
