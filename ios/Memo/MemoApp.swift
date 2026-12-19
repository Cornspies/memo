import BackgroundTasks
import MemoUI
import SwiftUI

private let syncTaskId = "memo.app.sync"

private final class SyncHooks: NSObject, BackgroundSyncHooks {
    func schedule(soon: Bool) {
        let request = BGAppRefreshTaskRequest(identifier: syncTaskId)
        request.earliestBeginDate = Date(timeIntervalSinceNow: soon ? 60 : 60 * 60)
        try? BGTaskScheduler.shared.submit(request)
    }

    func cancel() {
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: syncTaskId)
    }
}

private final class BackgroundSyncCompletion: NSObject, SyncCallback {
    private let task: BGAppRefreshTask

    init(task: BGAppRefreshTask) {
        self.task = task
    }

    func onComplete(success: Bool) {
        task.setTaskCompleted(success: success)
    }
}

private final class AppHost: ObservableObject {
    let controller: MemoIosController

    init() {
        let hooks = SyncHooks()
        let ctrl = MemoIosController(hooks: hooks)
        self.controller = ctrl

        BGTaskScheduler.shared.register(forTaskWithIdentifier: syncTaskId, using: nil) { task in
            guard let refresh = task as? BGAppRefreshTask else {
                task.setTaskCompleted(success: false)
                return
            }
            refresh.expirationHandler = {
                refresh.setTaskCompleted(success: false)
            }
            ctrl.runBackgroundSync(callback: BackgroundSyncCompletion(task: refresh))
        }
    }
}

private struct ComposeView: UIViewControllerRepresentable {
    let controller: MemoIosController

    func makeUIViewController(context: Context) -> UIViewController {
        controller.createViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

@main
struct MemoApp: App {
    @StateObject private var host = AppHost()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            ComposeView(controller: host.controller)
                .ignoresSafeArea()
        }
        .onChange(of: scenePhase) { phase in
            switch phase {
            case .active:
                host.controller.setForeground(active: true)
            case .background:
                host.controller.setForeground(active: false)
            default:
                break
            }
        }
    }
}
