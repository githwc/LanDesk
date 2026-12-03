using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace LanDesk.Core.Client;

/// <summary>
/// Ultra-low-latency Windows WASAPI PCM Audio Player (48kHz stereo 16-bit PCM)
/// for playing the remote PC's system audio during PC-to-PC remote control.
/// </summary>
public sealed class PcAudioPlayer : IDisposable
{
    private readonly object _lock = new();
    private WasapiOut? _wasapi;
    private BufferedWaveProvider? _buffer;
    private int _sampleRate;
    private int _channels;
    private volatile bool _muted;
    private volatile float _volumeGain = 1.0f;
    private volatile bool _disposed;

    /// <summary>
    /// Software PCM gain (0.0 .. 1.0) so adjusting viewer volume NEVER touches Windows system master volume!
    /// </summary>
    public float VolumeGain
    {
        get => _volumeGain;
        set => _volumeGain = Math.Clamp(value, 0f, 1f);
    }

    public bool Muted
    {
        get => _muted;
        set
        {
            _muted = value;
            if (value)
            {
                lock (_lock) { try { _buffer?.ClearBuffer(); } catch { } }
            }
        }
    }

    public void SubmitPcm(int sampleRate, int channels, byte[] pcmBytes)
    {
        if (_disposed || _muted || pcmBytes.Length == 0 || sampleRate <= 0 || channels <= 0) return;

        lock (_lock)
        {
            if (_disposed) return;
            try
            {
                if (_wasapi == null || _buffer == null || _sampleRate != sampleRate || _channels != channels)
                {
                    ReleaseLocked();
                    var fmt = new WaveFormat(sampleRate, 16, channels);
                    _buffer = new BufferedWaveProvider(fmt)
                    {
                        BufferDuration = TimeSpan.FromMilliseconds(120),
                        DiscardOnBufferOverflow = true,
                        ReadFully = true
                    };
                    _wasapi = new WasapiOut(AudioClientShareMode.Shared, useEventSync: true, latency: 12);
                    _wasapi.Init(_buffer);
                    _wasapi.Play();
                    _sampleRate = sampleRate;
                    _channels = channels;
                }

                // Prevent audio drift if network bursts queued >55ms (keeps PC-to-PC audio ~25-40ms!)
                if (_buffer.BufferedDuration.TotalMilliseconds > 55)
                {
                    _buffer.ClearBuffer();
                }

                float gain = _volumeGain;
                if (gain >= 0.995f)
                {
                    _buffer.AddSamples(pcmBytes, 0, pcmBytes.Length);
                }
                else
                {
                    var scaled = new byte[pcmBytes.Length];
                    for (int i = 0; i + 1 < pcmBytes.Length; i += 2)
                    {
                        short s = (short)(pcmBytes[i] | (pcmBytes[i + 1] << 8));
                        int v = Math.Clamp((int)MathF.Round(s * gain), short.MinValue, short.MaxValue);
                        scaled[i] = (byte)(v & 0xFF);
                        scaled[i + 1] = (byte)((v >> 8) & 0xFF);
                    }
                    _buffer.AddSamples(scaled, 0, scaled.Length);
                }
            }
            catch
            {
                ReleaseLocked();
            }
        }
    }

    private void ReleaseLocked()
    {
        try { _wasapi?.Stop(); } catch { }
        try { _wasapi?.Dispose(); } catch { }
        _wasapi = null;
        _buffer = null;
        _sampleRate = 0;
        _channels = 0;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        lock (_lock) ReleaseLocked();
    }
}
