import Flutter
import UIKit
import AVFoundation

public class LiveCastPlugin: NSObject, FlutterPlugin, FlutterStreamHandler, FlutterPlatformViewFactory {
    private let engine = LiveCastEngine()
    private var events: FlutterEventSink?
    private var pendingResult: FlutterResult?
    private var pickerResult: FlutterResult?

    public static func register(with registrar: FlutterPluginRegistrar) {
        let instance = LiveCastPlugin()
        let channel = FlutterMethodChannel(name: "com.zaka.livecast/core", binaryMessenger: registrar.messenger())
        registrar.addMethodCallDelegate(instance, channel: channel)
        let eventChannel = FlutterEventChannel(name: "com.zaka.livecast/state", binaryMessenger: registrar.messenger())
        eventChannel.setStreamHandler(instance)
        registrar.register(instance, withId: "livecast/view")
    }

    override init() {
        super.init()
        engine.onStats = { [weak self] stats in
            DispatchQueue.main.async { self?.events?(stats) }
        }
        engine.onLog = { msg in NSLog("[LiveCast] %@", msg) }
    }

    public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        let args = call.arguments as? [String: Any] ?? [:]
        switch call.method {
        case "initialize":
            result(nil)
        case "requestPermissions":
            requestPermissions(result)
        case "startPreview":
            let source = args["source"] as? String ?? "cam"
            result(engine.startPreview(sourceKey: source))
        case "stopPreview":
            engine.stopPreview(); result(nil)
        case "switchCamera":
            engine.switchCamera(); result(nil)
        case "applyOverlay":
            if let overlay = args["overlay"] as? [String: Any],
               let data = try? JSONSerialization.data(withJSONObject: overlay),
               let json = String(data: data, encoding: .utf8) {
                engine.applyOverlay(json: json)
            }
            result(nil)
        case "startStream":
            result(engine.startStream(config: args))
        case "stopStream":
            engine.stopStream(); result(nil)
        case "startServer":
            let port = args["port"] as? Int ?? 1935
            result(engine.startServer(port: port))
        case "stopServer":
            engine.stopServer(); result(nil)
        case "setMic":
            result(nil)
        case "startRecording", "stopRecording":
            result(false)
        case "pickMedia":
            pickMedia(type: args["type"] as? String ?? "image", result: result)
        case "appFilesPath":
            let dir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first?.path ?? NSTemporaryDirectory()
            result(dir)
        case "readConfig":
            result(readConfig())
        case "writeConfig":
            if let json = args["json"] as? String { writeConfig(json) }
            result(nil)
        default:
            result(FlutterMethodNotImplemented)
        }
    }

    private func requestPermissions(_ result: @escaping FlutterResult) {
        let group = DispatchGroup()
        var granted = true
        group.enter()
        AVCaptureDevice.requestAccess(for: .video) { ok in
            granted = granted && ok
            group.leave()
        }
        group.enter()
        AVCaptureDevice.requestAccess(for: .audio) { ok in
            granted = granted && ok
            group.leave()
        }
        group.notify(queue: .main) { result(granted) }
    }

    private func pickMedia(type: String, result: @escaping FlutterResult) {
        pickerResult = result
        let picker = UIImagePickerController()
        picker.mediaTypes = type == "video" ? ["public.movie"] : ["public.image"]
        picker.delegate = self
        guard let root = UIApplication.shared.keyWindow?.rootViewController else {
            result(nil); return
        }
        root.present(picker, animated: true)
    }

    private func configPath() -> URL {
        let dir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        return dir.appendingPathComponent("livecast_config.json")
    }

    private func readConfig() -> String? {
        try? String(contentsOf: configPath(), encoding: .utf8)
    }

    private func writeConfig(_ json: String) {
        try? json.write(to: configPath(), atomically: true, encoding: .utf8)
    }

    // MARK: - FlutterStreamHandler

    public func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? {
        self.events = events
        return nil
    }

    public func onCancel(withArguments arguments: Any?) -> FlutterError? {
        events = nil
        return nil
    }

    // MARK: - PlatformView

    public func createArgsCodec() -> FlutterMessageCodec? {
        FlutterStandardMessageCodec.sharedInstance()
    }

    public func create(withFrame frame: CGRect, viewIdentifier viewId: Int64, arguments args: Any?) -> FlutterPlatformView {
        LiveCastPlatformView(frame: frame, engine: engine)
    }
}

extension LiveCastPlugin: UIImagePickerControllerDelegate, UINavigationControllerDelegate {
    public func imagePickerController(_ picker: UIImagePickerController,
                                      didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
        picker.dismiss(animated: true)
        var path: String?
        if let url = info[.mediaURL] as? URL {
            path = copyToDocuments(url)
        } else if let image = info[.originalImage] as? UIImage,
                  let data = image.jpegData(compressionQuality: 0.95) {
            let file = FileManager.default.temporaryDirectory
                .appendingPathComponent("picked_\(Int(Date().timeIntervalSince1970)).jpg")
            try? data.write(to: file)
            path = file.path
        }
        pickerResult?(path)
        pickerResult = nil
    }

    public func imagePickerControllerDidCancel(_ picker: UIImagePickerController) {
        picker.dismiss(animated: true)
        pickerResult?(nil)
        pickerResult = nil
    }

    private func copyToDocuments(_ url: URL) -> String? {
        let dest = FileManager.default.temporaryDirectory.appendingPathComponent(url.lastPathComponent)
        try? FileManager.default.removeItem(at: dest)
        do {
            try FileManager.default.copyItem(at: url, to: dest)
            return dest.path
        } catch {
            return nil
        }
    }
}

final class LiveCastPlatformView: NSObject, FlutterPlatformView {
    private let container: UIView

    init(frame: CGRect, engine: LiveCastEngine) {
        container = engine.makeView()
        container.frame = frame
        super.init()
    }

    func view() -> UIView { container }
}
