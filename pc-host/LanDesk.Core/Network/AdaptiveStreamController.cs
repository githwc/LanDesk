namespace LanDesk.Core.Network;

public readonly record struct AdaptiveStreamMetrics(
    long NowMs,
    double ActualWireFps,
    int ActualWireKbps,
    long LastWriteMs,
    double EmaWriteMs,
    int QueueDelayMs,
    bool IsWanDirect,
    int VideoQueueDepth = 0,
    int SentFramesInWindow = 0,
    bool ScreenActive = false);

public readonly record struct AdaptiveStreamAction(
    bool BitrateChanged,
    int NewBitrateKbps,
    bool ResolutionChanged,
    int NewMaxWidth,
    bool PauseBriefly,
    int PauseMs,
    string? NoticeMessage);

/// <summary>
/// Dual-policy real-time stream controller supporting:
/// 1. "quality" (画质优先): Holds user's full resolution (e.g. 4K) and full LAN bitrate; only trims bitrate
///    under genuine sustained multi-window transport backpressure (NEVER collapsing to low-motion VBR wire rate!).
/// 2. "fps" (帧率优先): Protects the user's target FPS floor (e.g. 60fps on constrained 5G/Wi-Fi) ONLY when
///    real transport/queue backpressure is detected (NEVER falsely firing on an idle/static desktop!):
///    - Stage 1: Steps down encoder bitrate first (zero-glitch dynamic AMF/MFT bitrate update)
///    - Stage 2: Smoothly steps resolution down (3840 -> 2560 -> 1920 -> 1280 -> 960) if bitrate floor still starves
///    - Stage 3: Rapidly recovers bitrate & resolution once link clears!
/// </summary>
public sealed class AdaptiveStreamController
{
    private static readonly int[] ResolutionTiers = { 3840, 2560, 1920, 1280, 960 };

    public string PriorityMode { get; private set; } = "quality"; // "quality" | "fps"
    public int UserMaxWidth { get; private set; } = 1920;
    public int UserTargetFps { get; private set; } = 60;
    public int FpsPriorityFloor { get; private set; } = 60;
    public int UserBitrateKbps { get; private set; } = 20_000;

    public int EffectiveBitrateKbps { get; private set; } = 20_000;
    public int EffectiveMaxWidth { get; private set; } = 1920;

    private long _lastCongestionMs;
    private long _lowFpsSinceMs;
    private long _gpuStarvedSinceMs;
    private long _cleanSinceMs;
    private long _lastResChangeMs;
    private int _gpuCeilingWidth; // remembers hardware encoder max sustainable width (e.g. 2560 on RX 6700 XT @ 120fps) to prevent oscillation!
    private int _consecutiveQualityCongestionTicks;

    public AdaptiveStreamController(
        int userMaxWidth,
        int userTargetFps,
        int userBitrateKbps,
        string? priorityMode,
        int? fpsPriorityFloor,
        bool isWanDirect,
        bool hasHardBitrateCap)
    {
        Configure(userMaxWidth, userTargetFps, userBitrateKbps, priorityMode, fpsPriorityFloor, isWanDirect, hasHardBitrateCap, resetState: true);
    }

    public static string NormalizePriority(string? raw)
        => string.Equals(raw?.Trim(), "fps", StringComparison.OrdinalIgnoreCase) ? "fps" : "quality";

    public void Configure(
        int userMaxWidth,
        int userTargetFps,
        int userBitrateKbps,
        string? priorityMode,
        int? fpsPriorityFloor,
        bool isWanDirect,
        bool hasHardBitrateCap,
        bool resetState)
    {
        UserMaxWidth = Math.Clamp(userMaxWidth, 480, 3840);
        UserTargetFps = Math.Clamp(userTargetFps, 10, 144);
        UserBitrateKbps = Math.Clamp(userBitrateKbps, 500, 500_000);
        PriorityMode = NormalizePriority(priorityMode);

        int defaultFloor = UserTargetFps >= 120 ? 100 : (UserTargetFps >= 90 ? 80 : Math.Min(UserTargetFps, 60));
        int rawFloor = fpsPriorityFloor.GetValueOrDefault(defaultFloor);
        FpsPriorityFloor = Math.Clamp(rawFloor, Math.Min(20, UserTargetFps), UserTargetFps);

        if (resetState)
        {
            EffectiveMaxWidth = UserMaxWidth;
            EffectiveBitrateKbps = (isWanDirect && !hasHardBitrateCap)
                ? Math.Min(UserBitrateKbps, PriorityMode == "fps" ? 50_000 : 80_000)
                : UserBitrateKbps;
            _lowFpsSinceMs = 0;
            _gpuStarvedSinceMs = 0;
            _gpuCeilingWidth = 0;
            _cleanSinceMs = 0;
            _consecutiveQualityCongestionTicks = 0;
        }
        else
        {
            _gpuCeilingWidth = 0;
            _gpuStarvedSinceMs = 0;
            if (PriorityMode == "quality" || EffectiveMaxWidth > UserMaxWidth)
                EffectiveMaxWidth = UserMaxWidth;
            EffectiveBitrateKbps = Math.Min(EffectiveBitrateKbps, UserBitrateKbps);
            if (PriorityMode == "quality")
            {
                EffectiveBitrateKbps = UserBitrateKbps;
                _lowFpsSinceMs = 0;
                _consecutiveQualityCongestionTicks = 0;
            }
        }
    }

    public void OnUserBitrateChanged(int newUserBitrateKbps)
    {
        UserBitrateKbps = Math.Clamp(newUserBitrateKbps, 500, 500_000);
        EffectiveBitrateKbps = UserBitrateKbps;
        _consecutiveQualityCongestionTicks = 0;
    }

    public AdaptiveStreamAction Evaluate(in AdaptiveStreamMetrics m)
    {
        if (PriorityMode == "fps")
            return EvaluateFpsPriority(in m);
        return EvaluateQualityPriority(in m);
    }

    private AdaptiveStreamAction EvaluateQualityPriority(in AdaptiveStreamMetrics m)
    {
        // On LAN (!IsWanDirect), NEVER let transient Wi-Fi jitter or VBR idle bitrate choke a 50-500Mbps stream!
        // Require genuine sustained socket backpressure or severe standing RTT queue before stepping down.
        int severeQueueThresh = m.IsWanDirect ? 120 : 160;
        int mildQueueThresh = m.IsWanDirect ? 70 : 110;
        int cleanQueueThresh = m.IsWanDirect ? 35 : 45;
        long severeWriteThresh = m.IsWanDirect ? 75 : 95;
        long mildWriteThresh = m.IsWanDirect ? 38 : 48;

        int prevBr = EffectiveBitrateKbps;
        bool pause = false;
        int pauseMs = 0;

        bool severeBacklog = m.QueueDelayMs >= severeQueueThresh ||
                             m.LastWriteMs >= severeWriteThresh ||
                             m.EmaWriteMs >= (m.IsWanDirect ? 48.0 : 55.0) ||
                             m.VideoQueueDepth >= 5;
        bool mildBacklog = m.QueueDelayMs >= mildQueueThresh ||
                           m.LastWriteMs >= mildWriteThresh ||
                           m.EmaWriteMs >= (m.IsWanDirect ? 26.0 : 32.0) ||
                           m.VideoQueueDepth >= 4;

        if (severeBacklog)
        {
            _consecutiveQualityCongestionTicks++;
            if (m.IsWanDirect || _consecutiveQualityCongestionTicks >= 2)
            {
                // Step down proportionally from current cap (NEVER clamp to low-motion VBR ActualWireKbps * 0.76!)
                int minFloor = m.IsWanDirect ? 6_000 : Math.Min(UserBitrateKbps, 20_000);
                int stepped = Math.Max(minFloor, EffectiveBitrateKbps * 78 / 100);
                EffectiveBitrateKbps = Math.Min(EffectiveBitrateKbps, stepped);
                _lastCongestionMs = m.NowMs;
                if (m.QueueDelayMs >= severeQueueThresh || m.EmaWriteMs >= 60.0)
                {
                    pause = true;
                    pauseMs = 10;
                }
            }
        }
        else if (mildBacklog)
        {
            _consecutiveQualityCongestionTicks++;
            if (m.IsWanDirect || _consecutiveQualityCongestionTicks >= 3)
            {
                int minFloor = m.IsWanDirect ? 8_000 : Math.Min(UserBitrateKbps, 25_000);
                int stepped = Math.Max(minFloor, EffectiveBitrateKbps * 88 / 100);
                EffectiveBitrateKbps = Math.Min(EffectiveBitrateKbps, stepped);
                _lastCongestionMs = m.NowMs;
            }
        }
        else
        {
            _consecutiveQualityCongestionTicks = 0;
            // Rapidly restore full user bitrate as soon as socket write & queue delay are healthy!
            if (EffectiveBitrateKbps < UserBitrateKbps &&
                m.QueueDelayMs <= cleanQueueThresh &&
                m.EmaWriteMs <= (m.IsWanDirect ? 14.0 : 18.0) &&
                m.VideoQueueDepth <= 2 &&
                (m.NowMs - _lastCongestionMs) >= (m.IsWanDirect ? 700 : 500))
            {
                EffectiveBitrateKbps = Math.Min(UserBitrateKbps, Math.Max(EffectiveBitrateKbps + 24_000, EffectiveBitrateKbps * 150 / 100));
                _lastCongestionMs = m.NowMs - 250;
            }
        }

        return new AdaptiveStreamAction(
            BitrateChanged: EffectiveBitrateKbps != prevBr,
            NewBitrateKbps: EffectiveBitrateKbps,
            ResolutionChanged: false,
            NewMaxWidth: EffectiveMaxWidth,
            PauseBriefly: pause,
            PauseMs: pauseMs,
            NoticeMessage: null);
    }

    private AdaptiveStreamAction EvaluateFpsPriority(in AdaptiveStreamMetrics m)
    {
        int prevBr = EffectiveBitrateKbps;
        int prevW = EffectiveMaxWidth;

        double targetFrameMs = 1000.0 / Math.Max(20, FpsPriorityFloor);
        int floorKbps = MinBitrateForWidth(EffectiveMaxWidth);
        int softDownscaleTriggerKbps = SoftDownscaleTriggerForWidth(EffectiveMaxWidth);

        // CRITICAL: Low ActualWireFps on an idle/static desktop (0ms write, empty queue, 2ms LAN RTT)
        // is NOT network starvation! Only treat FPS as starved when transport/queue is genuinely backlogged!
        bool writeLagging = m.EmaWriteMs > Math.Max(12.0, targetFrameMs * 1.15) ||
                            m.LastWriteMs > (long)Math.Max(28.0, targetFrameMs * 2.2);
        bool rttBackedUp = m.QueueDelayMs >= (m.IsWanDirect ? 45 : 65);
        bool queueBackedUp = m.VideoQueueDepth >= 3;
        bool transportStruggling = writeLagging || rttBackedUp || queueBackedUp;
        bool fpsStarved = transportStruggling && m.ActualWireFps > 1.0 && m.ActualWireFps < FpsPriorityFloor * 0.88;
        bool congested = fpsStarved || writeLagging || rttBackedUp || m.VideoQueueDepth >= 4;

        if (congested)
        {
            _cleanSinceMs = 0;
            _lastCongestionMs = m.NowMs;
            if (_lowFpsSinceMs == 0) _lowFpsSinceMs = m.NowMs;

            // STAGE 1: Step down encoder bitrate smoothly to protect target FPS floor!
            bool severe = (fpsStarved && m.ActualWireFps < FpsPriorityFloor * 0.72) ||
                          m.EmaWriteMs > Math.Max(20.0, targetFrameMs * 1.8) ||
                          m.QueueDelayMs >= (m.IsWanDirect ? 85 : 110);
            int stepFactor = severe ? 62 : 78;

            // Only anchor to ActualWireKbps when the link was genuinely saturated (high write/queue backlog),
            // and never collapse more than 45% in a single 250ms tick!
            int stepped = Math.Max(floorKbps, EffectiveBitrateKbps * stepFactor / 100);
            int nextBr = stepped;
            if (severe && m.ActualWireKbps >= floorKbps && m.EmaWriteMs >= 16.0)
            {
                int wireTarget = Math.Max(floorKbps, (int)(m.ActualWireKbps * 0.78));
                int maxDropCap = Math.Max(floorKbps, EffectiveBitrateKbps * 55 / 100);
                nextBr = Math.Min(stepped, Math.Max(wireTarget, maxDropCap));
            }
            EffectiveBitrateKbps = Math.Max(floorKbps, Math.Min(EffectiveBitrateKbps, nextBr));

            // STAGE 2: If bitrate already hit near-floor AND transport is STILL starved for >= 1.25s,
            // smoothly downscale resolution one notch so 5G/Wi-Fi holds locked 60fps+!
            bool sustainedStarvation = (m.NowMs - _lowFpsSinceMs) >= 1250 && (m.NowMs - _lastResChangeMs) >= 2200;
            if (sustainedStarvation && EffectiveBitrateKbps <= softDownscaleTriggerKbps)
            {
                int lowerW = FindNextLowerTier(EffectiveMaxWidth);
                if (lowerW < EffectiveMaxWidth)
                {
                    EffectiveMaxWidth = lowerW;
                    int safeStart = m.ActualWireKbps > 800
                        ? Math.Clamp((int)(m.ActualWireKbps * 0.85), MinBitrateForWidth(lowerW), UserBitrateKbps)
                        : Math.Min(UserBitrateKbps, Math.Max(MinBitrateForWidth(lowerW), EffectiveBitrateKbps));
                    EffectiveBitrateKbps = safeStart;
                    _lastResChangeMs = m.NowMs;
                    _lowFpsSinceMs = 0;

                    return new AdaptiveStreamAction(
                        BitrateChanged: true,
                        NewBitrateKbps: EffectiveBitrateKbps,
                        ResolutionChanged: true,
                        NewMaxWidth: EffectiveMaxWidth,
                        PauseBriefly: false,
                        PauseMs: 0,
                        NoticeMessage: $"帧率优先：带宽受限，已自动降至 {FormatTierLabel(lowerW)} 以稳住 {FpsPriorityFloor}fps");
                }
            }

            bool pause = m.QueueDelayMs >= (m.IsWanDirect ? 105 : 135) || m.EmaWriteMs >= 48.0;
            return new AdaptiveStreamAction(
                BitrateChanged: EffectiveBitrateKbps != prevBr,
                NewBitrateKbps: EffectiveBitrateKbps,
                ResolutionChanged: false,
                NewMaxWidth: EffectiveMaxWidth,
                PauseBriefly: pause,
                PauseMs: pause ? 10 : 0,
                NoticeMessage: null);
        }

        // Link is healthy -> check for GPU HARDWARE ENCODER CEILING in FPS Priority mode!
        // Example: AMD RX 6700 XT (VCN 3.0) / RTX 2060 / Intel Iris Xe physically caps around ~60fps at 4K even on 1ms Gigabit LAN,
        // while delivering 120-144fps effortlessly at 2K! Step down once and lock _gpuCeilingWidth so it never oscillates!
        _lowFpsSinceMs = 0;
        if (m.ScreenActive && m.ActualWireFps >= 12.0 && m.ActualWireFps < FpsPriorityFloor * 0.84)
        {
            if (_gpuStarvedSinceMs == 0) _gpuStarvedSinceMs = m.NowMs;
            if ((m.NowMs - _gpuStarvedSinceMs) >= 2500 && (m.NowMs - _lastResChangeMs) >= 2500)
            {
                int lowerW = FindNextLowerTier(EffectiveMaxWidth);
                if (lowerW < EffectiveMaxWidth)
                {
                    EffectiveMaxWidth = lowerW;
                    _gpuCeilingWidth = lowerW;
                    _lastResChangeMs = m.NowMs;
                    _gpuStarvedSinceMs = 0;
                    return new AdaptiveStreamAction(
                        BitrateChanged: false,
                        NewBitrateKbps: EffectiveBitrateKbps,
                        ResolutionChanged: true,
                        NewMaxWidth: EffectiveMaxWidth,
                        PauseBriefly: false,
                        PauseMs: 0,
                        NoticeMessage: $"帧率优先：当前编码负载较高 ({m.ActualWireFps:0}fps)，已自动调整至 {FormatTierLabel(lowerW)} 以稳住 {FpsPriorityFloor}fps");
                }
            }
        }
        else
        {
            _gpuStarvedSinceMs = 0;
        }

        bool veryClean = m.QueueDelayMs <= (m.IsWanDirect ? 28 : 35) &&
                         m.EmaWriteMs <= Math.Max(10.0, targetFrameMs * 0.75) &&
                         m.VideoQueueDepth <= 2;

        if (veryClean)
        {
            if (_cleanSinceMs == 0) _cleanSinceMs = m.NowMs;

            // Ramp bitrate cleanly once clear for >= 1.0s
            if (EffectiveBitrateKbps < UserBitrateKbps && (m.NowMs - _lastCongestionMs) >= 1000)
            {
                int delta = Math.Max(3_000, EffectiveBitrateKbps / 3);
                EffectiveBitrateKbps = Math.Min(UserBitrateKbps, EffectiveBitrateKbps + delta);
                _lastCongestionMs = m.NowMs - 500;
            }

            // Step resolution back up once link has been clean for >= 4.5s (never above detected GPU encoder ceiling!)
            int upscaleCapW = _gpuCeilingWidth > 0 ? Math.Min(UserMaxWidth, _gpuCeilingWidth) : UserMaxWidth;
            if (EffectiveMaxWidth < upscaleCapW &&
                (m.NowMs - _cleanSinceMs) >= 4500 &&
                (m.NowMs - _lastResChangeMs) >= 5000)
            {
                int higherW = FindNextHigherTier(EffectiveMaxWidth, upscaleCapW);
                int requiredHeadroom = ComfortableUpscaleThresholdForWidth(higherW);
                if (higherW > EffectiveMaxWidth && EffectiveBitrateKbps >= requiredHeadroom)
                {
                    EffectiveMaxWidth = higherW;
                    _lastResChangeMs = m.NowMs;
                    _cleanSinceMs = m.NowMs;
                    return new AdaptiveStreamAction(
                        BitrateChanged: EffectiveBitrateKbps != prevBr,
                        NewBitrateKbps: EffectiveBitrateKbps,
                        ResolutionChanged: true,
                        NewMaxWidth: EffectiveMaxWidth,
                        PauseBriefly: false,
                        PauseMs: 0,
                        NoticeMessage: $"帧率优先：网络恢复充裕，已自动升回 {FormatTierLabel(higherW)}");
                }
            }
        }
        else
        {
            _cleanSinceMs = 0;
        }

        return new AdaptiveStreamAction(
            BitrateChanged: EffectiveBitrateKbps != prevBr,
            NewBitrateKbps: EffectiveBitrateKbps,
            ResolutionChanged: EffectiveMaxWidth != prevW,
            NewMaxWidth: EffectiveMaxWidth,
            PauseBriefly: false,
            PauseMs: 0,
            NoticeMessage: null);
    }

    public static int MinBitrateForWidth(int width) => width switch
    {
        >= 3840 => 5_500,
        >= 2560 => 3_200,
        >= 1920 => 1_800,
        >= 1280 => 1_000,
        _ => 700
    };

    private static int SoftDownscaleTriggerForWidth(int width) => width switch
    {
        >= 3840 => 9_000,
        >= 2560 => 5_000,
        >= 1920 => 2_800,
        >= 1280 => 1_500,
        _ => 0
    };

    private static int ComfortableUpscaleThresholdForWidth(int targetWidth) => targetWidth switch
    {
        >= 3840 => 18_000,
        >= 2560 => 10_000,
        >= 1920 => 5_000,
        >= 1280 => 2_600,
        _ => 1_500
    };

    private static int FindNextLowerTier(int curW)
    {
        foreach (int t in ResolutionTiers)
        {
            if (t < curW) return t;
        }
        return curW;
    }

    private static int FindNextHigherTier(int curW, int userMaxW)
    {
        int best = curW;
        for (int i = ResolutionTiers.Length - 1; i >= 0; i--)
        {
            int t = ResolutionTiers[i];
            if (t > curW && t <= userMaxW)
            {
                best = t;
                break;
            }
        }
        return best > curW ? best : Math.Min(userMaxW, curW);
    }

    private static string FormatTierLabel(int w) => w switch
    {
        >= 3840 => "4K",
        >= 2560 => "2K",
        >= 1920 => "1080P",
        >= 1280 => "720P",
        _ => $"{w}p"
    };
}
