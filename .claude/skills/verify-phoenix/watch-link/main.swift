// Drives the real WorkoutManager with HealthKit's session calls replaced, so the link to the iPhone can hang.
import Foundation
import HealthKit

typealias Done = @convention(block) (Bool, NSError?) -> Void

final class Fake: @unchecked Sendable {
    static let shared = Fake()
    let lock = NSRecursiveLock()
    var states: [ObjectIdentifier: HKWorkoutSessionState] = [:]
    var sessions: [HKWorkoutSession] = []
    var mirrors = 0
    var delivered: [String] = []
    /// Whether a send is answered, given how many times mirroring has started.
    var answers: (Int) -> Bool = { _ in true }
}

func replace(_ cls: AnyClass, _ name: String, _ block: Any) {
    guard let m = class_getInstanceMethod(cls, NSSelectorFromString(name)) else { fatalError("no \(cls).\(name)") }
    method_setImplementation(m, imp_implementationWithBlock(block))
}

func install() {
    let f = Fake.shared
    let auth: @convention(block) (AnyObject, AnyObject?, AnyObject?, @escaping Done) -> Void = { _, _, _, d in d(true, nil) }
    replace(HKHealthStore.self, "requestAuthorizationToShareTypes:readTypes:completion:", auth)
    let status: @convention(block) (AnyObject, AnyObject) -> Int = { _, _ in 2 }
    replace(HKHealthStore.self, "authorizationStatusForType:", status)
    let state: @convention(block) (HKWorkoutSession) -> Int = { s in
        f.lock.withLock { (f.states[ObjectIdentifier(s)] ?? .notStarted).rawValue }
    }
    replace(HKWorkoutSession.self, "state", state)
    let start: @convention(block) (HKWorkoutSession, NSDate?) -> Void = { s, _ in
        f.lock.withLock { f.states[ObjectIdentifier(s)] = .running; f.sessions.append(s) }
    }
    replace(HKWorkoutSession.self, "startActivityWithDate:", start)
    let stop: @convention(block) (HKWorkoutSession, NSDate?) -> Void = { s, d in
        f.lock.withLock { f.states[ObjectIdentifier(s)] = .stopped }
        s.delegate?.workoutSession(s, didChangeTo: .stopped, from: .running, date: (d as Date?) ?? Date())
    }
    replace(HKWorkoutSession.self, "stopActivityWithDate:", stop)
    let end: @convention(block) (HKWorkoutSession) -> Void = { s in f.lock.withLock { f.states[ObjectIdentifier(s)] = .ended } }
    replace(HKWorkoutSession.self, "end", end)
    let mirror: @convention(block) (HKWorkoutSession, @escaping Done) -> Void = { _, d in
        f.lock.withLock { f.mirrors += 1 }
        d(true, nil)
    }
    replace(HKWorkoutSession.self, "startMirroringToCompanionDeviceWithCompletion:", mirror)
    let unmirror: @convention(block) (HKWorkoutSession, @escaping Done) -> Void = { _, d in d(true, nil) }
    replace(HKWorkoutSession.self, "stopMirroringToCompanionDeviceWithCompletion:", unmirror)
    let send: @convention(block) (HKWorkoutSession, NSData, @escaping Done) -> Void = { _, data, d in
        let ok = f.lock.withLock { () -> Bool in
            guard f.answers(f.mirrors) else { return false }
            f.delivered.append(String(decoding: data as Data, as: UTF8.self)); return true
        }
        if ok { d(true, nil) } // else: never answered
    }
    replace(HKWorkoutSession.self, "sendDataToRemoteWorkoutSession:completion:", send)
    let b: AnyClass = HKLiveWorkoutBuilder.self
    let collect: @convention(block) (AnyObject, NSDate, @escaping Done) -> Void = { _, _, d in d(true, nil) }
    replace(b, "beginCollectionWithStartDate:completion:", collect)
    replace(b, "endCollectionWithEndDate:completion:", collect)
    let finish: @convention(block) (AnyObject, @escaping @convention(block) (HKWorkout?, NSError?) -> Void) -> Void = { _, d in d(nil, nil) }
    replace(b, "finishWorkoutWithCompletion:", finish)
}

@MainActor func launch(_ id: Int) -> HKWorkoutConfiguration {
    let c = HKWorkoutConfiguration()
    c.activityType = .traditionalStrengthTraining
    c.locationType = .indoor
    c.lapLength = HKQuantity(unit: .meter(), doubleValue: Double(id))
    return c
}

@MainActor var failures = 0
@MainActor func expect(_ what: String, within s: Double, _ ok: @MainActor () -> Bool) async {
    let t = Date()
    while !ok(), Date().timeIntervalSince(t) < s { try? await Task.sleep(for: .milliseconds(50)) }
    let pass = ok()
    if !pass { failures += 1 }
    print("\(pass ? "PASS" : "FAIL") \(what) (\(String(format: "%.1f", Date().timeIntervalSince(t))) s)")
}

@MainActor func scenario(_ name: String, answers: @escaping (Int) -> Bool, _ body: @MainActor (WorkoutManager, Fake) async -> Void) async {
    print("-- \(name)")
    let f = Fake.shared
    f.lock.withLock { f.mirrors = 0; f.delivered = []; f.sessions = []; f.answers = answers }
    await body(WorkoutManager(), f)
}

@MainActor func run() async {
    install()
    await scenario("healthy link", answers: { _ in true }) { m, f in
        Task { await m.start(launch(11)) }
        await expect("recording", within: 3) { m.isRunning }
        await expect("phone told it is recording", within: 3) { f.delivered.contains { $0.contains("\"started\":true") } }
        Task { await m.start(launch(11)) }
        await expect("Retry announces again", within: 3) { f.delivered.filter { $0.contains("\"started\":true") }.count == 2 }
        await expect("without mirroring again", within: 0) { f.mirrors == 1 }
        m.endByUser()
        await expect("End finishes", within: 3) { !m.isRunning }
        await expect("phone told the user ended it", within: 1) { f.delivered.contains { $0.contains("endedOnWatch") } }
    }
    await scenario("link dead from the start: Retry, End, Retry", answers: { _ in false }) { m, f in
        Task { await m.start(launch(12)) }
        await expect("recording", within: 3) { m.isRunning }
        let before = f.mirrors
        Task { await m.start(launch(12)) }
        await expect("Retry reconnects", within: 20) { f.mirrors > before }
        m.endByUser()
        Task { await m.start(launch(12)) }
        await expect("End finishes and Retry starts a new session", within: 20) { f.sessions.count == 2 && m.isRunning && !m.isEnding }
        m.endByUser()
        await expect("End finishes", within: 20) { !m.isRunning }
    }
    await scenario("link dead until mirrored again", answers: { $0 >= 2 }) { m, f in
        Task { await m.start(launch(13)) }
        await expect("phone hears it without a tap", within: 20) { f.delivered.contains { $0.contains("\"started\":true") } }
        await expect("same session kept", within: 0) { f.sessions.count == 1 && m.isRunning }
        m.endByUser()
        await expect("End finishes", within: 3) { !m.isRunning }
    }
    print(failures == 0 ? "ALL PASS" : "\(failures) FAILED")
    exit(failures == 0 ? 0 : 1)
}

setbuf(stdout, nil)
Task { @MainActor in await run() }
RunLoop.main.run()
