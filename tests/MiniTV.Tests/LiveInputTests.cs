namespace MiniTV.Tests;

public class LiveInputTests
{
    [Fact]
    public void ExtractsRtpPayloadAfterCsrcAndExtensionWithPadding()
    {
        byte[] header = [0xb1, 0xa1, 0, 1, 0, 0, 0, 1, 0, 0, 0, 2, 0, 0, 0, 3,
            0xbe, 0xde, 0, 1, 0, 0, 0, 0];
        byte[] payload = new byte[188];
        payload[0] = 0x47;
        byte[] packet = [.. header, .. payload, 0, 0, 3];

        Assert.Equal(payload, LiveInput.RtpPayload(packet, 33).ToArray());
        Assert.True(LiveInput.RtpPayload(packet, 96).IsEmpty);
        Assert.True(LiveInput.RtpPayload(packet.AsMemory(0, 19), 33).IsEmpty);
    }

    [Theory]
    [InlineData("m=video 0 RTP/AVP 33\r\n", 33)]
    [InlineData("m=video 0 RTP/AVP 96\r\na=rtpmap:96 MP2T/90000\r\n", 96)]
    public void ReadsStaticAndDynamicMpegTsPayloads(string track, int expected)
    {
        var description = "v=0\r\na=control:*\r\n" + track + "a=control:trackID=1\r\n";

        Assert.Equal((expected, "trackID=1", "*"), RtspInput.ParseSdp(description));
    }
}
