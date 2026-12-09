namespace MiniTV;

internal sealed record LiveVideoFormat(uint Width, uint Height, bool MayBeInterlaced)
{
    internal static LiveVideoFormat? Read(ReadOnlySpan<byte> sps, bool hevc)
    {
        Span<byte> bytes = stackalloc byte[Math.Min(sps.Length, 1024)];
        var length = 0;
        var zeros = 0;
        foreach (var value in sps)
        {
            if (length == bytes.Length)
                break;
            if (zeros == 2 && value == 3)
            {
                zeros = 0;
                continue;
            }
            bytes[length++] = value;
            zeros = value == 0 ? zeros + 1 : 0;
        }

        var bits = new Bits(bytes[..length]);
        return hevc ? ReadHevc(ref bits) : ReadAvc(ref bits);
    }

    private static LiveVideoFormat? ReadAvc(ref Bits bits)
    {
        var profile = bits.Read(8);
        bits.Skip(16);
        bits.Unsigned(); // seq_parameter_set_id
        var chroma = 1;
        if (profile is 100 or 110 or 122 or 244 or 44 or 83 or 86 or 118 or 128 or 138 or 139 or 134 or 135 or 144)
        {
            chroma = bits.Unsigned();
            if (chroma > 3)
                return null;
            var separateColours = chroma == 3 && bits.Flag();
            bits.Unsigned(); // bit_depth_luma_minus8
            bits.Unsigned(); // bit_depth_chroma_minus8
            bits.Skip(1);
            if (bits.Flag())
            {
                for (var list = 0; list < (chroma == 3 ? 12 : 8); list++)
                {
                    if (!bits.Flag())
                        continue;
                    var scale = 8;
                    for (var index = 0; index < (list < 6 ? 16 : 64) && scale != 0; index++)
                        scale = (scale + bits.Signed()) & 255;
                }
            }
            if (separateColours)
                chroma = 0;
        }

        bits.Unsigned(); // log2_max_frame_num_minus4
        var order = bits.Unsigned();
        if (order > 2)
            return null;
        if (order == 0)
            bits.Unsigned();
        if (order == 1)
        {
            bits.Skip(1);
            bits.Signed();
            bits.Signed();
            var count = bits.Unsigned();
            if (count > 255)
                return null;
            for (var index = 0; index < count; index++)
                bits.Signed();
        }
        bits.Unsigned(); // max_num_ref_frames
        bits.Skip(1);
        var width = (bits.Unsigned() + 1) * 16;
        var mapHeight = (bits.Unsigned() + 1) * 16;
        var frameOnly = bits.Flag();
        if (!frameOnly)
            bits.Skip(1);
        bits.Skip(1);
        var height = mapHeight * (frameOnly ? 1 : 2);
        return Size(ref bits, width, height, chroma, interlaced: !frameOnly);
    }

    private static LiveVideoFormat? ReadHevc(ref Bits bits)
    {
        bits.Skip(4);
        var subLayers = bits.Read(3);
        if (subLayers > 6)
            return null;
        bits.Skip(1 + 96); // sps_temporal_id_nesting_flag and general_profile_tier_level
        Span<int> flags = stackalloc int[6];
        for (var index = 0; index < subLayers; index++)
            flags[index] = bits.Read(2);
        if (subLayers > 0)
            bits.Skip((8 - subLayers) * 2);
        for (var index = 0; index < subLayers; index++)
            bits.Skip(((flags[index] & 2) != 0 ? 88 : 0) + ((flags[index] & 1) != 0 ? 8 : 0));

        bits.Unsigned(); // sps_seq_parameter_set_id
        var chroma = bits.Unsigned();
        if (chroma > 3)
            return null;
        if (chroma == 3 && bits.Flag())
            chroma = 0;
        var width = bits.Unsigned();
        var height = bits.Unsigned();
        return Size(ref bits, width, height, chroma, interlaced: false);
    }

    private static LiveVideoFormat? Size(ref Bits bits, int width, int height, int chroma, bool interlaced)
    {
        if (bits.Flag())
        {
            var x = chroma is 1 or 2 ? 2 : 1;
            var y = (chroma == 1 ? 2 : 1) * (interlaced ? 2 : 1);
            width -= x * (bits.Unsigned() + bits.Unsigned());
            height -= y * (bits.Unsigned() + bits.Unsigned());
        }
        return bits.Valid && width is > 0 and <= 8192 && height is > 0 and <= 8192
            ? new LiveVideoFormat((uint)width, (uint)height, interlaced) : null;
    }

    private ref struct Bits
    {
        private readonly ReadOnlySpan<byte> bytes;
        private int position;

        public Bits(ReadOnlySpan<byte> bytes) => this.bytes = bytes;
        public bool Valid => position <= bytes.Length * 8;
        public bool Flag() => Read(1) == 1;
        public void Skip(int count) => position += count;

        public int Read(int count)
        {
            var end = position + count;
            if (end > bytes.Length * 8)
            {
                position = end;
                return 0;
            }
            var value = 0;
            while (position < end)
            {
                value = (value << 1) | (bytes[position / 8] >> (7 - position % 8) & 1);
                position++;
            }
            return value;
        }

        public int Unsigned()
        {
            var zeros = 0;
            while (!Flag() && Valid && zeros < 20)
                zeros++;
            if (Valid && zeros < 20)
                return (1 << zeros) - 1 + Read(zeros);
            position = bytes.Length * 8 + 1;
            return 0;
        }

        public int Signed()
        {
            var code = Unsigned();
            return (code & 1) != 0 ? (code + 1) / 2 : -(code / 2);
        }
    }
}
