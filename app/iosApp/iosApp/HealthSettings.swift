import HealthKit
import SwiftUI

struct HealthSettings: View {
    let portal: PortalBrowserPresentation
    let config: HealthArchiveConfig
    @ObservedObject var sync: HealthSync
    @Environment(\.dismiss) private var dismiss
    @State private var selection = Set<String>()
    @State private var automatic = true
    @State private var range = HealthDayCalendar.utc.recent(1)
    @State private var confirmStop = false
    @State private var confirmSync = false
    @State private var initialized = false

    private var calendar: HealthDayCalendar { config.calendar }
    private var configured: Bool { sync.hasStoredState && !sync.isLegacyDestination }
    private var requiresConfirm: Bool { sync.needsReconfirmation(for: portal) }
    private var proposed: HealthDays? { automatic ? nil : range }
    private var scope: String { proposed?.description(using: calendar) ?? "自动接续可读取的历史和新增记录" }
    private var savedSelection: Set<String> { sync.selected(for: config) }
    private var suggestion: HealthDays? { sync.suggestion(for: config) }
    private var completedAt: Date? { sync.completedAt(for: config) }
    private var unchanged: Bool {
        configured && !requiresConfirm && proposed == sync.window && selection == savedSelection
    }
    private var target: String { ArchiveDestination(portal)?.origin ?? "" }

    private var manualFooter: String {
        if let note = config.resolvedDayBoundaryNote {
            return "仅检查所选日期，含起止当天。\(note) 空白日期不上传。切回自动可继续历史进度。"
        }
        return "仅检查所选日期，含起止当天。空白日期不上传。切回自动可继续历史进度。"
    }

    var body: some View {
        NavigationView {
            Form {
                Section {
                    if let active = sync.window {
                        Text("已确认范围 · " + active.description(using: calendar)).font(.footnote)
                    } else if configured {
                        if let last = completedAt, let suggestion {
                            Text("可读取的历史记录已回填").bold()
                            Text("上次完整同步 " + last.formatted(date: .abbreviated, time: .shortened)).font(.footnote)
                            Text("建议日期 · " + suggestion.description(using: calendar)).font(.footnote)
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
                        if let suggestion, selection == savedSelection {
                            Button("使用建议日期 · " + suggestion.description(using: calendar)) { range = suggestion }
                        }
                        DatePicker("开始", selection: Binding(
                            get: { calendar.start(range.first) },
                            set: { range.first = calendar.day($0); range.last = max(range.first, range.last) }
                        ), in: ...Date(), displayedComponents: .date)
                        DatePicker("结束", selection: Binding(
                            get: { calendar.start(range.last) },
                            set: { range.last = calendar.day($0) }
                        ), in: calendar.start(range.first)...Date(), displayedComponents: .date)
                    }
                } header: { Text("同步范围 · " + config.resolvedTimeZoneLabel) } footer: {
                    if automatic {
                        Text("每类从上次确认的位置继续。只补主机缺少的记录，保留迟到的更正和删除。历史回填后建议从上次完整同步日查到今天。")
                    } else {
                        Text(manualFooter)
                    }
                }
                .onChange(of: automatic) { enabled in
                    if !enabled { range = sync.window ?? suggestion ?? calendar.recent(1) }
                }
                .environment(\.timeZone, calendar.timeZone)
                .environment(\.calendar, Calendar(identifier: .gregorian))
                .disabled(sync.busy)

                Section {
                    ForEach(config.groups) { group in
                        let count = HealthMetric.resolve(group.metrics).count
                        if count > 0 {
                            Toggle(group.label + " · " + String(count) + " 项", isOn: Binding(
                                get: { selection.contains(group.id) },
                                set: { if $0 { selection.insert(group.id) } else { selection.remove(group.id) } }
                            ))
                        }
                    }
                } header: { Text("选择读取范围") } footer: {
                    Text("可在「健康」中逐项调整读取权限。未获授权的类型不会有可读数据。")
                }.disabled(sync.busy)

                Section {
                    Text(target).font(.footnote.monospaced()).bold()
                    Text(config.resolvedPurpose).font(.footnote)
                    if unchanged {
                        Button(sync.paused ? "继续同步" : (automatic ? "检查并补齐" : "检查所选日期的新记录")) { sync.continueSync() }
                    } else {
                        let label = requiresConfirm ? "确认并继续同步" : (configured ? "应用范围并同步" : "授权并开始同步")
                        Button(label) {
                            confirmSync = true
                        }.disabled(selection.isEmpty || target.isEmpty)
                    }
                } header: { Text("同步至私人主机") } footer: {
                    Text("更改范围不会清除主机记录。锁屏或离线时保留进度，解锁后可继续。")
                }.disabled(sync.busy)

                if sync.hasStoredState {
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
            selection = savedSelection
            automatic = sync.window == nil
            range = sync.window ?? suggestion ?? calendar.recent(1)
            initialized = true
        }
    }
}
