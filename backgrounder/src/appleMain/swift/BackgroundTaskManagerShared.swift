import Foundation

// Bundled into the framework by SKIE (src/appleMain/swift). Gives Swift the
// same `BackgroundTaskManager.shared` spelling Kotlin has, instead of the raw
// `companion.sharedInstance()` the Objective-C bridge exposes.
public extension BackgroundTaskManager {
    /// The process-wide instance. Created lazily on first access on iOS and
    /// macOS; call `companion.create(...)` first only if you need an event
    /// listener or, on iOS, a custom tick identifier.
    static var shared: BackgroundTaskManager {
        BackgroundTaskManager.companion.sharedInstance()
    }
}

public extension BackgroundTaskManager {
    #if os(iOS)
    /// Install the process manager before first access to shared.
    static func create(
        tickIdentifier: String,
        eventListener: any BackgrounderEventListener = BackgrounderEventListenerCompanion.shared.Noop
    ) throws -> BackgroundTaskManager {
        try companion.create(tickIdentifier: tickIdentifier, eventListener: eventListener)
    }
    #elseif os(macOS)
    /// Install the process manager with a custom listener before first access to shared.
    static func create(
        eventListener: any BackgrounderEventListener = BackgrounderEventListenerCompanion.shared.Noop
    ) throws -> BackgroundTaskManager {
        try companion.create(eventListener: eventListener)
    }
    #endif

    /// Run an async operation with platform background time. Swift errors retain their concrete type.
    func run<Value: Sendable>(
        taskId: String,
        operation: @escaping @Sendable () async throws -> Value
    ) async throws -> Value {
        let adapter = SwiftOperation(operation)
        defer { adapter.cancel() }
        return try await withTaskCancellationHandler {
            try Task.checkCancellation()
            let value = try await run(taskId: taskId, task: adapter)
            try Task.checkCancellation()
            guard let box = value as? SwiftOperationResult<Value> else {
                throw SwiftOperationError.missingResult
            }
            return try box.result.get()
        } onCancel: {
            adapter.cancel()
        }
    }
}

private enum SwiftOperationError: Error {
    case missingResult
}

// Kotlin transports the box as an opaque reference, including nil values and Swift-only errors.
private final class SwiftOperationResult<Value: Sendable>: NSObject {
    let result: Result<Value, Error>
    init(_ result: Result<Value, Error>) { self.result = result }
}

// The lock protects publication of the Swift task against concurrent cancellation.
private final class SwiftOperation<Value: Sendable>: NSObject, KotlinSuspendFunction0, @unchecked Sendable {
    private let operation: @Sendable () async throws -> Value
    private let lock = NSLock()
    private var running: Task<Void, Never>?
    private var cancelled = false

    init(_ operation: @escaping @Sendable () async throws -> Value) {
        self.operation = operation
    }

    func __invoke(completionHandler: @escaping @Sendable (Any?, (any Error)?) -> Void) {
        lock.withLock {
            let wasCancelled = cancelled
            running = Task { [operation] in
                do {
                    if wasCancelled { throw CancellationError() }
                    try Task.checkCancellation()
                    let value = try await operation()
                    completionHandler(SwiftOperationResult<Value>(.success(value)), nil)
                } catch {
                    completionHandler(SwiftOperationResult<Value>(.failure(error)), nil)
                }
            }
        }
    }

    func cancel() {
        let task = lock.withLock {
            cancelled = true
            return running
        }
        task?.cancel()
    }
}
