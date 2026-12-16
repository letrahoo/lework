import HealthKit
import SwiftUI

struct HealthSettings: View {
    let portal: PortalBrowserPresentation
    @ObservedObject var sync: HealthSync
    @Environment(\.dismiss) private var dismiss
    @State private var selection = Set<String>()
    @State private var automatic = true
    @State private var range = HealthDays.recent(1)
    @State private var confirmStop = false
    @State private var confirmSync = false
    @State private var initialized = false

    private var configured: Bool { sync.destination != nil }
    private var proposed: HealthDays? { automatic ? nil : range }
    private var scope: String { proposed?.description ?? "自动接续可读取的历史和新增记录" }
    private var unchanged: Bool { configured && proposed == sync.window && selection == sync.selected }
    private var target: String { ArchiveDestination(portal)?.origin ?? "" }

    var body: some View {
        NavigationView {
            Form {
                Section {
                    if let active = sync.window {
                        Text("已确认范围 · " + active.description).font(.footnote)
                    } else if configured {
                        if let last = sync.completedAt, let suggestion = sync.suggestion {
                            Text("可读取的历史记录已回填").bold()
                            Text("上次完整同步 " + last.formatted(date: .abbreviated, time: .shortened)).font(.footnote)
                            Text("建议日期 · " + suggestion.description).font(.footnote)
                        } else {
                            Text("自动接续历史 · 完成后显示建议日期").font(.footnote)
                        }
                    }
                    Text(sync.message).accessibilityLabel("同步状态，" + sync.message)
                    if !sync.progress.isEmpty { Text(sync.progress).font(.footnote).monospacedDigit() }
                    if let date = sync.lastUpload {
                        Text("上次入库 " + date.formatted(date: .abbreviated, time: .shortened)).font(.footnote)
                    }
                    if !sync.backgroundNotice.isEmpty { Text(sync.backgroundNotice) }
                    if sync.busy {
                        HStack { ProgressView(); Button("暂停") { sync.pause() } }
                    } else if configured && !sync.paused {
                        Button("暂停自动同步") { sync.pause() }
                    }
                } header: { Text("同步进度") }
                Section {
                    Toggle("自动接续历史和新增记录", isOn: $automatic)
                    if !automatic {
                        if let suggestion = sync.suggestion, selection == sync.selected {
                            Button("使用建议日期 · " + suggestion.description) { range = suggestion }
                        }
                        DatePicker("开始", selection: Binding(
                            get: { HealthDays.start(range.first) },
                            set: { range.first = HealthDays.day($0); range.last = max(range.first, range.last) }
                        ), in: ...Date(), displayedComponents: .date)
                        DatePicker("结束", selection: Binding(
                            get: { HealthDays.start(range.last) },
                            set: { range.last = HealthDays.day($0) }
                        ), in: HealthDays.start(range.first)...Date(), displayedComponents: .date)
                    }
                } header: { Text("同步范围 · 上海时间") } footer: {
                    if automatic {
                        Text("每类从上次确认的位置继续。只补主机缺少的记录，保留迟到的更正和删除。历史回填后建议从上次完整同步日查到今天。")
                    } else {
                        Text("仅检查所选日期，含起止当天。睡眠按前一天中午至当天中午归日。空白日期不上传。切回自动可继续历史进度。")
                    }
                }
                .onChange(of: automatic) { enabled in
                    if !enabled { range = sync.window ?? sync.suggestion ?? .recent(1) }
                }
                .environment(\.timeZone, HealthDays.zone)
                .environment(\.calendar, Calendar(identifier: .gregorian))
                .disabled(sync.busy)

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
                } header: { Text("选择读取范围") } footer: {
                    Text("可在「健康」中逐项调整读取权限。未获授权的类型不会有可读数据。")
                }.disabled(sync.busy)

                Section {
                    Text(target).font(.footnote.monospaced()).bold()
                    Text("先用记录编号核对缺口，再将缺少的样本、来源和设备型号发往此私人主机，用于睡眠、训练与恢复趋势分析。只读 Apple 健康。对话中的 AI 读取需另行授权。").font(.footnote)
                    if unchanged {
                        Button(sync.paused ? "继续同步" : (automatic ? "检查并补齐" : "检查所选日期的新记录")) { sync.continueSync() }
                    } else {
                        Button(configured ? "应用范围并同步" : "授权并开始同步") {
                            confirmSync = true
                        }.disabled(selection.isEmpty)
                    }
                } header: { Text("同步至私人主机") } footer: {
                    Text("更改范围不会清除主机记录。锁屏或离线时保留进度，解锁后可继续。")
                }.disabled(sync.busy)

                if sync.destination != nil {
                    Button("停止并清除本机进度", role: .destructive) { confirmStop = true }
                }
            }
            .navigationTitle("Apple 健康")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("完成") { dismiss() } }
            .confirmationDialog("\(scope) · 确认将 \(selection.count) 组记录同步至 \(target)？",
                                isPresented: $confirmSync, titleVisibility: .visible) {
                Button("同意并继续") { Task { await sync.enable(portal, groups: selection, range: proposed) } }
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
        .onAppear {
            guard !initialized else { return }
            selection = sync.selected
            automatic = sync.window == nil
            range = sync.window ?? sync.suggestion ?? .recent(1)
            initialized = true
        }
    }
}
