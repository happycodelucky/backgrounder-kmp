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
    static func main() async {
        let manager = BackgroundTaskManager.shared
        manager.start()
        defer { manager.shutdown() }
        do {
            _ = try await manager.run(taskId: "test.failure", task: FailingTask())
            fatalError("Expected a thrown worker error")
        } catch {
            precondition(error.localizedDescription.contains("BackgrounderSmoke"), "Unexpected error: \(error)")
        }
    }
}
