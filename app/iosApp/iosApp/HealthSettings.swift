import HealthKit
import SwiftUI

struct HealthSettings: View {
    let portal: PortalBrowserPresentation
    @ObservedObject var sync: HealthSync
    @Environment(\.dismiss) private var dismiss
    @State private var selection = Set<String>()
    @State private var confirmStop = false
    @State private var confirmSync = false

    var body: some View {
        NavigationView {
            Form {
                Section {
                    Text("用于查看睡眠、训练和恢复趋势。仅将你授权的历史记录和后续变更同步到下方私人主机，包括记录的时间、来源、设备型号和样本编号。")
                    Text(ArchiveDestination(portal)?.origin ?? "").font(.footnote.monospaced()).bold()
                    Text("不写入苹果健康。归档与 AI 授权分开，只有主人在对话中允许读取健康摘要时，才会向所选模型提供汇总。")
                } header: { Text("同步目的与去向") }
                Section {
                    Text(sync.message).accessibilityLabel("同步状态，" + sync.message)
                    if let date = sync.lastUpload {
                        Text("上次入库 " + date.formatted(date: .abbreviated, time: .shortened))
                    }
                    if !sync.backgroundNotice.isEmpty { Text(sync.backgroundNotice) }
                    if sync.busy {
                        HStack { ProgressView(); Button("暂停本次同步") { sync.cancel() } }
                    } else if sync.destination != nil {
                        Button("继续同步") { sync.resume() }
                    }
                }
                Section {
                    ForEach(HealthMetric.groups.map(\.0), id: \.self) { group in
                        let count = HealthMetric.catalog.filter { $0.group == group }.count
                        if count > 0 {
                            Toggle(group + " · " + String(count) + " 项", isOn: Binding(
                                get: { selection.contains(group) },
                                set: { if $0 { selection.insert(group) } else { selection.remove(group) } }
                            ))
                        }
                    }
                    Button(sync.destination == nil ? "授权并开始同步" : "按所选类别重新回填") {
                        confirmSync = true
                    }.disabled(selection.isEmpty)
                } header: { Text("选择读取范围") } footer: {
                    Text("可在系统授权页逐项决定，也可随时在「健康」中调整。首次回填可能较久，保持前台可加快同步。锁屏或离线时会在下次打开后补传。")
                }.disabled(sync.busy)
                if sync.destination != nil {
                    Button("停止自动同步", role: .destructive) { confirmStop = true }
                }
            }
            .navigationTitle("Apple 健康")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("完成") { dismiss() } }
            .confirmationDialog("确认将所选历史和新增记录同步至 " + (ArchiveDestination(portal)?.origin ?? "") + "？",
                                isPresented: $confirmSync, titleVisibility: .visible) {
                Button("同意并继续") { Task { await sync.enable(portal, groups: selection) } }
                Button("取消", role: .cancel) {}
            }
            .alert("停止自动同步？", isPresented: $confirmStop) {
                Button("停止", role: .destructive) { sync.disable() }
                Button("取消", role: .cancel) {}
            } message: { Text("清除本机同步进度，保留主机上的历史记录。系统读取权限可在「健康」中撤销。") }
        }
        .navigationViewStyle(.stack)
        .preferredColorScheme(.dark)
        .tint(Color(red: 0.68, green: 0.86, blue: 0.57))
        .onAppear { selection = sync.selected }
    }
}
