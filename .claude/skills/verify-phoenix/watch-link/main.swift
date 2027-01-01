// Drives the real WorkoutManager with HealthKit's session calls replaced, so the link to the iPhone can hang or lag.
import Foundation
import HealthKit

typealias Done = @convention(block) (Bool, NSError?) -> Void

/// HealthKit as the watch sees it. Callbacks arrive on any thread, so all state is behind one lock.
final class Fake: @unchecked Sendable {
    static let shared = Fake()
    private let lock = NSRecursiveLock()
    private var states: [ObjectIdentifier: HKWorkoutSessionState] = [:]
    private var _started: [HKWorkoutSession] = []
    private var _mirrors = 0
    private var _delivered: [(session: HKWorkoutSession, text: String)] = []
    private var _saves = 0
    private var _answersSend: (Int) -> Bool = { _ in true }
    private var _mirrorDelay: (Int) -> Double? = { _ in 0 }
    private var _replyDelay: (Int) -> Double? = { _ in nil }
    private var _beginDelay = 0.0
    private var _recovered: HKWorkoutSession?

    private func locked<T>(_ body: () -> T) -> T { lock.withLock(body) }

    var started: Int { locked { _started.count } }
    var mirrors: Int { locked { _mirrors } }
    var delivered: [(session: HKWorkoutSession, text: String)] { locked { _delivered } }
    var announcements: Int { delivered.filter { $0.text.contains("\"started\":true") }.count }
    /// Workouts whose builder was finished, which is what saves them.
    var saves: Int { locked { _saves } }
    /// Whether a send is answered, given how many times mirroring has started.
    var answersSend: (Int) -> Bool { get { locked { _answersSend } } set { locked { _answersSend = newValue } } }
    /// Seconds until the nth start of mirroring is answered; nil for never.
    var mirrorDelay: (Int) -> Double? { get { locked { _mirrorDelay } } set { locked { _mirrorDelay = newValue } } }
    /// Seconds to begin collecting, so a launch can arrive while a workout is still starting.
    var beginDelay: Double { get { locked { _beginDelay } } set { locked { _beginDelay = newValue } } }
    /// Seconds until the iPhone replies to a send that HealthKit never answers, given how many times mirroring
    /// has started; nil when it got nothing.
    var replyDelay: (Int) -> Double? { get { locked { _replyDelay } } set { locked { _replyDelay = newValue } } }
    var recovered: HKWorkoutSession? { get { locked { _recovered } } set { locked { _recovered = newValue } } }

    func reset() {
        locked {
            _started = []; _mirrors = 0; _delivered = []; _saves = 0; _recovered = nil
            _answersSend = { _ in true }; _mirrorDelay = { _ in 0 }; _replyDelay = { _ in nil }; _beginDelay = 0
        }
    }
    func state(_ s: HKWorkoutSession) -> HKWorkoutSessionState { locked { states[ObjectIdentifier(s)] ?? .notStarted } }
    func set(_ s: HKWorkoutSession, _ state: HKWorkoutSessionState) { locked { states[ObjectIdentifier(s)] = state } }
    func start(_ s: HKWorkoutSession) { locked { states[ObjectIdentifier(s)] = .running; _started.append(s) } }
    func mirror() -> Double? { locked { _mirrors += 1; return _mirrorDelay(_mirrors) } }
    func save() { locked { _saves += 1 } }
    /// True when HealthKit answers the send.
    func deliver(_ s: HKWorkoutSession, _ data: Data) -> Bool {
        locked {
            guard _answersSend(_mirrors) else { return false }
            _delivered.append((s, String(decoding: data, as: UTF8.self)))
            return true
        }
    }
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
    let recover: @convention(block) (AnyObject, @escaping @convention(block) (HKWorkoutSession?, NSError?) -> Void) -> Void = { _, d in d(f.recovered, nil) }
    replace(HKHealthStore.self, "recoverActiveWorkoutSessionWithCompletion:", recover)
    let state: @convention(block) (HKWorkoutSession) -> Int = { f.state($0).rawValue }
    replace(HKWorkoutSession.self, "state", state)
    let start: @convention(block) (HKWorkoutSession, NSDate?) -> Void = { s, _ in f.start(s) }
    replace(HKWorkoutSession.self, "startActivityWithDate:", start)
    let stop: @convention(block) (HKWorkoutSession, NSDate?) -> Void = { s, d in
        f.set(s, .stopped)
        s.delegate?.workoutSession(s, didChangeTo: .stopped, from: .running, date: (d as Date?) ?? Date())
    }
    replace(HKWorkoutSession.self, "stopActivityWithDate:", stop)
    let end: @convention(block) (HKWorkoutSession) -> Void = { f.set($0, .ended) }
    replace(HKWorkoutSession.self, "end", end)
    let mirror: @convention(block) (HKWorkoutSession, @escaping Done) -> Void = { _, d in
        guard let delay = f.mirror() else { return }
        DispatchQueue.global().asyncAfter(deadline: .now() + delay) { d(true, nil) }
    }
    replace(HKWorkoutSession.self, "startMirroringToCompanionDeviceWithCompletion:", mirror)
    let unmirror: @convention(block) (HKWorkoutSession, @escaping Done) -> Void = { _, d in d(true, nil) }
    replace(HKWorkoutSession.self, "stopMirroringToCompanionDeviceWithCompletion:", unmirror)
    let send: @convention(block) (HKWorkoutSession, NSData, @escaping Done) -> Void = { s, data, d in
        if f.deliver(s, data as Data) { return d(true, nil) }
        guard let delay = f.replyDelay(f.mirrors),
              let id = (try? JSONDecoder().decode(WatchWorkoutMessage.self, from: data as Data))?.workoutId else { return }
        DispatchQueue.global().asyncAfter(deadline: .now() + delay) {
            s.delegate?.workoutSession?(s, didReceiveDataFromRemoteWorkoutSession: [Data("{\"workoutId\":\(id),\"startedAtMs\":1}".utf8)])
        }
    }
    replace(HKWorkoutSession.self, "sendDataToRemoteWorkoutSession:completion:", send)
    let b: AnyClass = HKLiveWorkoutBuilder.self
    let collect: @convention(block) (AnyObject, NSDate, @escaping Done) -> Void = { _, _, d in d(true, nil) }
    let begin: @convention(block) (AnyObject, NSDate, @escaping Done) -> Void = { _, _, d in
        DispatchQueue.global().asyncAfter(deadline: .now() + f.beginDelay) { d(true, nil) }
    }
    replace(b, "beginCollectionWithStartDate:completion:", begin)
    replace(b, "endCollectionWithEndDate:completion:", collect)
    let finish: @convention(block) (AnyObject, @escaping @convention(block) (HKWorkout?, NSError?) -> Void) -> Void = { _, d in f.save(); d(nil, nil) }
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
@MainActor func expect(_ what: String, within s: Double = 0, _ ok: @MainActor () -> Bool) async {
    let t = Date()
    while !ok(), Date().timeIntervalSince(t) < s { try? await Task.sleep(for: .milliseconds(50)) }
    let pass = ok()
    if !pass { failures += 1 }
    print("\(pass ? "PASS" : "FAIL") \(what) (\(String(format: "%.1f", Date().timeIntervalSince(t))) s)")
}
func wait(_ s: Double) async { try? await Task.sleep(for: .seconds(s)) }

@MainActor func scenario(_ name: String, _ body: @MainActor (WorkoutManager, Fake) async -> Void) async {
    print("-- \(name)")
    Fake.shared.reset()
    await body(WorkoutManager(), .shared)
}

@MainActor func run() async {
    install()
    await scenario("healthy link") { m, f in
        Task { await m.start(launch(11)) }
        await expect("recording", within: 3) { m.isRunning }
        await expect("phone told it is recording", within: 3) { f.announcements == 1 }
        Task { await m.start(launch(11)) }
        await expect("Retry announces again", within: 3) { f.announcements == 2 }
        await expect("without mirroring again") { f.mirrors == 1 }
        m.endByUser()
        await expect("End finishes and saves", within: 3) { !m.isRunning && f.saves == 1 }
        await expect("phone told the user ended it") { f.delivered.contains { $0.text.contains("endedOnWatch") } }
    }
    await scenario("dead link: End, Retry") { m, f in
        f.answersSend = { _ in false }
        Task { await m.start(launch(12)) }
        await expect("recording", within: 3) { m.isRunning }
        m.endByUser()
        Task { await m.start(launch(12)) }
        await expect("End saves and Retry starts a new session", within: 10) { f.saves == 1 && f.started == 2 && m.isRunning && !m.isEnding }
        m.endByUser()
        await expect("End finishes and saves", within: 10) { !m.isRunning && f.saves == 2 }
    }
    await scenario("dead link that revives when mirrored again") { m, f in
        f.answersSend = { $0 >= 2 }
        Task { await m.start(launch(13)) }
        await expect("phone hears it without a tap", within: 10) { f.announcements == 1 }
        await expect("same session kept") { f.started == 1 && m.isRunning }
        m.endByUser()
        await expect("End finishes and saves", within: 3) { !m.isRunning && f.saves == 1 }
    }
    await scenario("dead link after the automatic reconnects are used up: Retry") { m, f in
        f.answersSend = { $0 >= 5 }
        Task { await m.start(launch(14)) }
        await expect("reconnects three times", within: 30) { f.mirrors == 4 }
        await wait(8)
        await expect("then leaves it to Retry") { f.mirrors == 4 && f.announcements == 0 && m.isRunning }
        Task { await m.start(launch(14)) }
        await expect("Retry reconnects and the phone hears it", within: 10) { f.mirrors == 5 && f.announcements == 1 }
        m.endByUser()
        await expect("End finishes and saves", within: 3) { !m.isRunning && f.saves == 1 }
    }
    await scenario("slow link: the phone replies but HealthKit does not answer the send") { m, f in
        f.answersSend = { _ in false }
        f.replyDelay = { _ in 0.2 }
        Task { await m.start(launch(15)) }
        await expect("recording", within: 3) { m.isRunning }
        await wait(8)
        await expect("the working link is left alone") { f.mirrors == 1 && m.isRunning }
        m.endByUser()
        await expect("End finishes and saves", within: 10) { !m.isRunning && f.saves == 1 }
    }
    await scenario("very slow link: the phone replies after the send gave up") { m, f in
        f.answersSend = { _ in false }
        f.replyDelay = { _ in 5.5 }
        f.mirrorDelay = { $0 == 1 ? 0 : 1 }
        Task { await m.start(launch(23)) }
        await expect("recording", within: 3) { m.isRunning }
        await wait(20)
        await expect("it is mirrored again once at most") { f.mirrors == 2 && m.isRunning }
        m.endByUser()
        await expect("End finishes and saves", within: 10) { !m.isRunning && f.saves == 1 }
    }
    await scenario("the phone replies late, then the new mirror is dead: Retry") { m, f in
        f.answersSend = { $0 >= 3 }
        f.replyDelay = { $0 == 1 ? 5.5 : nil }
        f.mirrorDelay = { $0 == 1 ? 0 : 1 }
        Task { await m.start(launch(24)) }
        await expect("mirrors again", within: 10) { f.mirrors == 2 }
        await wait(2)
        Task { await m.start(launch(24)) }
        await expect("the tap reconnects and the phone hears it", within: 20) { f.announcements == 1 && f.mirrors == 3 }
        m.endByUser()
        await expect("End finishes and saves", within: 3) { !m.isRunning && f.saves == 1 }
    }
    await scenario("a late Retry arrives while an older workout saves and a newer one waits") { m, f in
        f.answersSend = { $0 >= 2 }
        f.beginDelay = 1
        Task { await m.start(launch(25)) }
        await expect("starting", within: 3) { f.started == 1 }
        Task { await m.start(launch(26)) }
        await expect("saving the older workout", within: 5) { m.isEnding }
        Task { await m.start(launch(25)) }
        await expect("the newer workout records", within: 20) { f.delivered.contains { $0.text.contains("\"workoutId\":26") } && m.isRunning }
        await expect("the older one is saved") { f.saves == 1 && f.started == 2 }
        m.endByUser()
        await expect("End finishes and saves", within: 3) { !m.isRunning && f.saves == 2 }
    }
    await scenario("mirroring answers after its deadline") { m, f in
        f.mirrorDelay = { $0 == 1 ? 6 : nil }
        Task { await m.start(launch(16)) }
        await expect("records over the mirror that did start", within: 20) { m.isRunning && f.announcements == 1 && f.mirrors == 1 }
        m.endByUser()
        await expect("End finishes and saves", within: 3) { !m.isRunning && f.saves == 1 }
    }
    await scenario("mirroring never answers") { m, f in
        f.mirrorDelay = { _ in nil }
        var gaveUp = false
        Task { await m.start(launch(17)); gaveUp = true }
        await expect("gives up before the phone offers Retry at 60 s", within: 58) { gaveUp && f.started == 0 }
        f.mirrorDelay = { _ in 0 }
        Task { await m.start(launch(17)) }
        await expect("Retry records", within: 3) { m.isRunning && f.announcements == 1 }
        m.endByUser()
        await expect("End finishes and saves", within: 3) { !m.isRunning && f.saves == 1 }
    }
    await scenario("the third mirroring attempt answers during the last one") { m, f in
        f.mirrorDelay = { $0 == 3 ? 27 : nil }
        Task { await m.start(launch(20)) }
        await expect("records over the mirror that did start", within: 58) { m.isRunning && f.announcements == 1 && f.mirrors == 4 }
        m.endByUser()
        await expect("End finishes and saves", within: 3) { !m.isRunning && f.saves == 1 }
    }
    await scenario("Retry while the watch is still starting") { m, f in
        f.mirrorDelay = { $0 <= 4 ? nil : 0 }
        Task { await m.start(launch(21)) }
        await expect("mirroring", within: 3) { f.mirrors == 1 }
        Task { await m.start(launch(21)) }
        await expect("the tap starts it again once the first start fails", within: 58) { m.isRunning && f.announcements == 1 }
        m.endByUser()
        await expect("End finishes, saves and stays ended", within: 3) { !m.isRunning && f.saves == 1 && f.started == 1 }
    }
    await scenario("Retry while the watch is reconnecting") { m, f in
        f.answersSend = { $0 >= 6 }
        f.mirrorDelay = { $0 == 1 || $0 >= 6 ? 0 : nil }
        Task { await m.start(launch(22)) }
        await expect("reconnecting", within: 10) { f.mirrors == 2 }
        Task { await m.start(launch(22)) }
        await expect("the tap reconnects again once the first reconnect fails", within: 75) { f.announcements == 1 && m.isRunning }
        m.endByUser()
        await expect("End finishes and saves", within: 3) { !m.isRunning && f.saves == 1 }
    }
    await scenario("a new workout starts while a recovered one is still mirroring") { m, f in
        let old = try! HKWorkoutSession(healthStore: HKHealthStore(), configuration: launch(0).plain)
        f.set(old, .running)
        f.recovered = old
        f.mirrorDelay = { $0 == 1 ? 3 : 0 }
        UserDefaults.standard.set(NSNumber(value: 18), forKey: "PhoenixWorkoutId")
        m.recover()
        await expect("recovered", within: 2) { m.isRunning }
        Task { await m.start(launch(19)) }
        await expect("the recovered workout saves and the new one starts", within: 2) { f.saves == 1 && f.started == 1 && f.announcements == 1 }
        await wait(4)
        await expect("nothing about the new workout goes over the old session") {
            !f.delivered.contains { $0.session === old && $0.text.contains("19") }
        }
        m.endByUser()
        await expect("End finishes and saves", within: 3) { !m.isRunning && f.saves == 2 }
    }
    print(failures == 0 ? "ALL PASS" : "\(failures) FAILED")
    exit(failures == 0 ? 0 : 1)
}

extension HKWorkoutConfiguration {
    var plain: HKWorkoutConfiguration { lapLength = nil; return self }
}

setbuf(stdout, nil)
Task { @MainActor in await run() }
RunLoop.main.run()
