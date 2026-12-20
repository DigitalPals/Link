/* Exercise the Gateway's wideband encoder, including actual redundant speech
 * and continuous transmission during silence. No network or microphone. */
#include <opus.h>
#include <math.h>
#include <stdio.h>

int main(void)
{
    int error, protected = 0, audible = 0, recovered = 0, concealed = 0;
    OpusEncoder *encoder = opus_encoder_create(16000, 1, OPUS_APPLICATION_VOIP, &error);
    if (!encoder || opus_encoder_ctl(encoder, OPUS_SET_BITRATE(32000)) ||
        opus_encoder_ctl(encoder, OPUS_SET_COMPLEXITY(5)) ||
        opus_encoder_ctl(encoder, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE)) ||
        opus_encoder_ctl(encoder, OPUS_SET_INBAND_FEC(1)) ||
        opus_encoder_ctl(encoder, OPUS_SET_PACKET_LOSS_PERC(10)) ||
        opus_encoder_ctl(encoder, OPUS_SET_DTX(0)))
        return 1;
    OpusDecoder *decoder = opus_decoder_create(16000, 1, &error);
    if (!decoder) return 1;
    opus_int16 input[320], output[320];
    unsigned char packet[1275];
    for (int frame = 0; frame < 150; frame++) {
        for (int i = 0; i < 320; i++) {
            double t = (frame * 320 + i) / 16000.0;
            double phase = 6.283185307 * (172 * t + 5 * t * t);
            input[i] = frame < 100 ? 9000 * sin(phase) + 3000 * sin(3 * phase) : 0;
        }
        int bytes = opus_encode(encoder, input, 320, packet, sizeof(packet));
        if (bytes <= 1) return 1;
        /* Drop every tenth speech frame. Recover from the next packet.
         * For a burst of two consecutive losses the older one needs PLC. */
        if (frame < 100 && (frame % 10 == 8 || frame == 47)) continue;
        if (frame == 49) {
            if (opus_decode(decoder, NULL, 0, output, 320, 0) != 320) return 1;
            concealed++;
        }
        if (frame < 100 && frame % 10 == 9) {
            if (opus_decode(decoder, packet, bytes, output, 320, 1) != 320) return 1;
            int signal = 0;
            for (int i = 0; i < 320; i++)
                if (output[i] > 1000 || output[i] < -1000) signal = 1;
            if (signal && opus_packet_has_lbrr(packet, bytes) == 1) recovered++;
        }
        if (opus_decode(decoder, packet, bytes, output, 320, 0) != 320)
            return 1;
        if (frame < 100 && opus_packet_get_bandwidth(packet) == OPUS_BANDWIDTH_WIDEBAND &&
            opus_packet_has_lbrr(packet, bytes) == 1) protected++;
        for (int i = 0; i < 320; i++)
            if (output[i] > 1000 || output[i] < -1000) audible = 1;
    }
    opus_encoder_destroy(encoder);
    opus_decoder_destroy(decoder);
    printf("%s host encode/decode, %d wideband frames with FEC\n", opus_get_version_string(), protected);
    printf("%d lost frames recovered with FEC, %d burst frame concealed\n", recovered, concealed);
    return !audible || !protected || !recovered || concealed != 1;
}
