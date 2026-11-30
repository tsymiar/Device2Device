#include <cstdarg>
#include <cstring>
#include <cstdio>
#include <unistd.h>

#ifndef LOG_TAG
#define LOG_TAG "Pcm2Wav"
#endif

#include <utils/logging.h>
#include <utils/FileUtils.h>

const char wavTag[] = {'W', 'A', 'V', 'E'};
const char fileID[] = {'R', 'I', 'F', 'F'};
const char fmtHdrID[] = {'f', 'm', 't', ' '};
const char dataHdrID[] = {'d', 'a', 't', 'a'};

int writeShort(char *l, int s)
{
    char byte[2];
    byte[1] = (char) (s << 16 >> 24);
    byte[0] = (char) (s << 24 >> 24);
    memcpy(l, byte, 2);
    return 2;
}

int writeInt(char *l, int n)
{
    char buf[4];
    buf[3] = (char) (n >> 24);
    buf[2] = (char) (n << 8 >> 24);
    buf[1] = (char) (n << 16 >> 24);
    buf[0] = (char) (n << 24 >> 24);
    memcpy(l, buf, 4);
    return 4;
}

int writeChars(char *l, const char id[], size_t s)
{
    memcpy(l, id, s);
    return s;
}

class WaveHeader {
public:
    struct Content {
        char WavTag[4];
        short FormatTag;

        char FileID[4];
        char FmtHdrID[4];
        char DataHdrID[4];

        int FileLen;
        int FmtHdrLen;
        int DataHdrLen;

        short Channels;
        short BlockAlign;
        short BitsPerSample;
        int SamplesPerSec;
        int AvgBytesPerSec;
    };

    // header 由调用方提供（44 字节），不再写进 1 字节的 static 数组
    static char *getHeader(Content content, char *header)
    {
        memcpy(content.WavTag, wavTag, 4);
        memcpy(content.FileID, fileID, 4);
        memcpy(content.FmtHdrID, fmtHdrID, 4);
        memcpy(content.DataHdrID, dataHdrID, 4);

        // writeX 返回本次写入字节数，必须累加游标；否则所有字段都写进头 8 字节互相覆盖
        int len = writeChars(header, content.FileID, 4);
        len += writeInt(header + len, content.FileLen);
        len += writeChars(header + len, content.WavTag, 4);
        len += writeChars(header + len, content.FmtHdrID, 4);
        len += writeInt(header + len, content.FmtHdrLen);
        len += writeShort(header + len, content.FormatTag);
        len += writeShort(header + len, content.Channels);
        len += writeInt(header + len, content.SamplesPerSec);
        len += writeInt(header + len, content.AvgBytesPerSec);
        len += writeShort(header + len, content.BlockAlign);
        len += writeShort(header + len, content.BitsPerSample);
        len += writeChars(header + len, content.DataHdrID, 4);
        writeInt(header + len, content.DataHdrLen);
        return header;
    }

};

// PCM 数据流式拷贝，任意时长都不会爆栈；采样率/声道按录音配置写入 WAV 头
int convertAudioFiles(const char *from, const char *target, int sampleRate, int channels)
{
    if (sampleRate <= 0 || channels <= 0) {
        LOGE("invalid audio params: rate=%d ch=%d", sampleRate, channels);
        return -1;
    }
    // 只对父目录建目录；MakeDirs 逐级创建，若直接传文件路径会把文件名建成文件夹
    std::string dirOf(target);
    size_t slash = dirOf.find_last_of('/');
    if (slash == std::string::npos) {
        LOGE("invalid target '%s'", target);
        return -4;
    }
    dirOf.resize(slash == 0 ? 1 : slash);
    if (FileUtils::MakeDirs(dirOf.c_str()) < 0) {
        LOGE("make dirs for '%s' failed", dirOf.c_str());
        return -3;
    }
    // 清理历史上被误建为目录的同名项，避免 fopen("wb") 撞 EISDIR
    rmdir(target);
    FILE *fin = fopen(from, "rb");
    if (fin == nullptr) {
        LOGE("can not load '%s' file!", from);
        return -2;
    }
    fseek(fin, 0, SEEK_END);
    long pcmSize = ftell(fin);
    fseek(fin, 0, SEEK_SET);
    if (pcmSize <= 0) {
        fclose(fin);
        LOGE("empty pcm '%s'", from);
        return -2;
    }

    WaveHeader::Content content{};
    content.FileLen = (int) (pcmSize + (44 - 8));
    content.FmtHdrLen = 16;
    content.BitsPerSample = 16;
    content.Channels = (short) channels;
    content.FormatTag = 0x0001;
    content.SamplesPerSec = sampleRate;
    content.BlockAlign = (short) (content.Channels * content.BitsPerSample / 8);
    content.AvgBytesPerSec = content.BlockAlign * content.SamplesPerSec;
    content.DataHdrLen = (int) pcmSize;

    FILE *fout = fopen(target, "wb");
    if (fout == nullptr) {
        fclose(fin);
        LOGE("can not open '%s' for write!", target);
        return -4;
    }

    char header[44];
    WaveHeader::getHeader(content, header);
    fwrite(header, 1, sizeof(header), fout);

    char buf[65536];
    size_t total = 0;
    size_t n;
    while ((n = fread(buf, 1, sizeof(buf), fin)) > 0) {
        if (fwrite(buf, 1, n, fout) != n) {
            LOGE("write to '%s' failed (disk full?)", target);
            total = 0;
            break;
        }
        total += n;
    }
    fclose(fin);

    int stat = (total == (size_t) pcmSize) ? 0 : -5;
    if (stat < 0) {
        LOGE("pcm copy incomplete: %zu/%ld bytes", total, pcmSize);
    }
    fclose(fout);
    LOGI("convertAudioFiles: %ld bytes -> '%s' (rate=%d ch=%d)", pcmSize, target, sampleRate, channels);
    return stat;
}
