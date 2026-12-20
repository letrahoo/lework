import type { NotificationChannelType, NotificationChannelTypeMeta } from '@lework/protocol'
import { barkChannelAdapter } from './channels/bark.ts'
import { feishuChannelAdapter } from './channels/feishu.ts'
import { telegramChannelAdapter } from './channels/telegram.ts'
import { webhookChannelAdapter } from './channels/webhook.ts'
import { wecomChannelAdapter } from './channels/wecom.ts'
import type { NotificationChannelAdapter } from './types.ts'

export class NotificationChannelRegistry {
  private readonly adapters = new Map<NotificationChannelType, NotificationChannelAdapter>()

  constructor(initialAdapters: NotificationChannelAdapter[] = []) {
    for (const adapter of initialAdapters) {
      this.register(adapter)
    }
  }

  register(adapter: NotificationChannelAdapter): void {
    this.adapters.set(adapter.meta.type, adapter)
  }

  get(type: NotificationChannelType): NotificationChannelAdapter | undefined {
    return this.adapters.get(type)
  }

  listMeta(): NotificationChannelTypeMeta[] {
    return [...this.adapters.values()].map(a => a.meta)
  }
}

export function createDefaultChannelRegistry(): NotificationChannelRegistry {
  return new NotificationChannelRegistry([
    feishuChannelAdapter,
    wecomChannelAdapter,
    telegramChannelAdapter,
    barkChannelAdapter,
    webhookChannelAdapter,
  ])
}
