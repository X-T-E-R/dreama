import CoreGraphics
import CoreML
import DreamaHostCore
import Foundation

/// `DreamaHost [--headless] [--port <n>] [--synthetic [--synthetic-display WxH]]
///             [--model <path> | --fake-model] [--compute-units ane|all|gpu|cpu] [--display <id>]
///             [--log-stderr]`
struct HostCommandLine {
    var headless = false
    var logToStderr = false
    var port: UInt16 = 48100
    var displayOverride: CGDirectDisplayID?
    var options = HostService.Options()

    static let usage = """
    usage: DreamaHost [--headless] [--port <n>] [--synthetic [--synthetic-display WxH]]
                      [--model <path.mlpackage> | --fake-model] [--compute-units ane|all|gpu|cpu]
                      [--display <CGDirectDisplayID>] [--log-stderr]
    """

    enum ParseError: Error, CustomStringConvertible {
        case message(String)
        var description: String { if case .message(let m) = self { return m }; return "" }
    }

    static func parse(_ args: [String]) throws -> HostCommandLine {
        var result = HostCommandLine()
        var i = 0
        func value(_ flag: String) throws -> String {
            i += 1
            guard i < args.count else { throw ParseError.message("\(flag) needs a value") }
            return args[i]
        }
        while i < args.count {
            let arg = args[i]
            switch arg {
            case "--headless": result.headless = true
            case "--log-stderr": result.logToStderr = true
            case "--port":
                guard let p = UInt16(try value(arg)), p > 0 else { throw ParseError.message("--port needs 1-65535") }
                result.port = p
            case "--synthetic":
                if case .screen = result.options.capture { result.options.capture = .synthetic(width: 1920, height: 1080) }
            case "--synthetic-display":
                let size = try parseSize(try value(arg))
                result.options.capture = .synthetic(width: size.0, height: size.1)
            case "--model": result.options.model = .coreML(URL(fileURLWithPath: try value(arg)))
            case "--fake-model": result.options.model = .fake(delayMs: 0)
            case "--compute-units": result.options.computeUnits = try parseUnits(try value(arg))
            case "--display":
                guard let id = UInt32(try value(arg)) else { throw ParseError.message("--display needs a number") }
                result.displayOverride = id
            case "-h", "--help": throw ParseError.message(usage)
            default:
                // LaunchServices may pass -psn_… or -NS…/-Apple… defaults; ignore those
                if arg.hasPrefix("-psn_") {
                    break
                } else if arg.hasPrefix("-NS") || arg.hasPrefix("-Apple") {
                    i += 1
                } else {
                    throw ParseError.message("unknown option \(arg)\n\(usage)")
                }
            }
            i += 1
        }
        return result
    }

    static func parseSize(_ s: String) throws -> (Int, Int) {
        let parts = s.lowercased().split(separator: "x").compactMap { Int($0) }
        guard parts.count == 2, parts[0] > 0, parts[1] > 0 else { throw ParseError.message("size must be WxH") }
        return (parts[0], parts[1])
    }

    static func parseUnits(_ s: String) throws -> MLComputeUnits {
        switch s {
        case "ane": return .cpuAndNeuralEngine
        case "all": return .all
        case "gpu": return .cpuAndGPU
        case "cpu": return .cpuOnly
        default: throw ParseError.message("--compute-units must be ane, all, gpu or cpu")
        }
    }
}
