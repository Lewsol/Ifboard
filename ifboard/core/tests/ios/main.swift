import Foundation

// 与 ios-port 的原始 PinDoc.swift 一起编译，直接核对旧客户端读写和冲突规则。
func load(_ name: String) throws -> PinDoc {
    let url = URL(fileURLWithPath: "ifboard/testdata/pins/\(name).json")
    return try JSONDecoder().decode(PinDoc.self, from: Data(contentsOf: url))
}

let before = try load("v1")
let offline = try load("offline")
let expected = try load("merged")
precondition(before.digest == "f30b90f743c7ea3b")
precondition(PinDoc.merge(before, offline, nowMs: 5000) == expected)
precondition(PinDoc.merge(offline, before, nowMs: 5000) == expected)
var restarted = PinDoc.decode(expected.encoded())!
precondition(PinDoc.merge(restarted, offline, nowMs: 6000) == expected)
restarted.setPinned("abc", nowMs: 1)
precondition(PinDoc.merge(before, restarted, nowMs: 6000).items[PinDoc.key(for: "abc")]?.ts == 2001)
