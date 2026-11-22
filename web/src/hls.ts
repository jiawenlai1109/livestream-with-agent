export interface HlsInstance {
  destroy(): void
  loadSource(url: string): void
  attachMedia(media: HTMLMediaElement): void
  on(
    event: string,
    callback: (event: string, data: { fatal: boolean }) => void,
  ): void
}
declare global {
  const Hls: {
    new (): HlsInstance
    isSupported(): boolean
    Events: { ERROR: string }
  }
}
