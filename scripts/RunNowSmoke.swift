import Backgrounder
import Foundation

// Exercise SKIE's generated protocol directly so a Swift wrapper cannot mask
// an unhandled NSError at the Kotlin/Native boundary.
private final class FailingTask: NSObject, KotlinSuspendFunction0 {
    func __invoke(completionHandler: @escaping @Sendable (Any?, (any Error)?) -> Void) {
        completionHandler(nil, NSError(domain: "BackgrounderSmoke", code: 42))
    }
}

@main
struct RunNowSmoke {
    static func main() async throws {
        #if os(macOS)
        let manager = try BackgroundTaskManager.create()
        #else
        let manager = try BackgroundTaskManager.create(tickIdentifier: "dev.example.tick")
        #endif
        precondition(manager === BackgroundTaskManager.shared)
        do {
            _ = try WorkInput.companion.ofMap(map: ["": WorkValueStringValue(value: "invalid")])
            fatalError("An empty key must throw")
        } catch {}
        manager.start()
        defer { manager.shutdown() }
        let value: Int = try await manager.run(taskId: "test.integer") { 42 }
        precondition(value == 42)
        let optional: String? = try await manager.run(taskId: "test.nil") { nil }
        precondition(optional == nil)
        enum SampleError: Error { case original }
        do {
            let _: Int = try await manager.run(taskId: "test.typed") { throw SampleError.original }
            fatalError("Expected typed error")
        } catch SampleError.original {}
        let duration = try BackgrounderTime.shared.duration(seconds: 12.25)
        precondition(BackgrounderTime.shared.seconds(duration: duration) == 12.25)
        do {
            _ = try BackoffPolicyLinear(initialDelay: duration, maxAttempts: 0)
            fatalError("Invalid backoff must throw")
        } catch {}
        do {
            _ = try manager.cancel(taskId: "")
            fatalError("An empty id must throw")
        } catch {}
        let operation = Task {
            try await manager.run(taskId: "test.cancellation") {
                try await Task.sleep(for: .seconds(30))
            }
        }
        try await Task.sleep(for: .milliseconds(50))
        operation.cancel()
        do {
            try await operation.value
            fatalError("Expected cancellation")
        } catch is CancellationError {}
        do {
            _ = try await manager.run(taskId: "test.failure", task: FailingTask())
            fatalError("Expected a thrown worker error")
        } catch {
            precondition(error.localizedDescription.contains("BackgrounderSmoke"), "Unexpected error: \(error)")
        }
    }
}
