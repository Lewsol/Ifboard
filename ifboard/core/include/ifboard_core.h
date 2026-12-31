// SPDX-License-Identifier: LGPL-2.1-or-later
#pragma once
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    const uint8_t *data;
    size_t len;
    size_t count;
} IfbBuffer;

typedef IfbBuffer IfbCodes;
typedef struct IfbDict IfbDict;
typedef struct {
    uint32_t lines, header, words, codes, bad;
} IfbSession;

// 两段 UTF-8 输入只在调用期间借用，长度为零时指针可为空。out 由调用者提供。
// 返回 0 表示成功，count 为去重前条数，零条时 data 为空指针且 len 为零。
// 非零表示参数错误或内部失败，禁止覆盖或删除原码表。
int32_t ifb_codes_build(const uint8_t *input, size_t input_len,
                        const uint8_t *place, size_t place_len, IfbCodes *out);

// 字表索引只读，可以跨文件共享。所有使用它的调用结束后释放一次。
int32_t ifb_dict_new(const uint8_t *table, size_t len, IfbDict **out);
void ifb_dict_free(IfbDict *dict);

// 每份文件用一个清零的会话，成功或中止后直接丢弃，无需释放。
// 每批为完整的 UTF-8 逻辑行，以 LF 分隔并结尾。输出按行分隔，count 为累计条数。
// 普通词为「词\t音节」，编码词为「编码\t位置\t原始权重\t正文1[\t正文2…]」。
// 同一行共用位置和权重，编码词条数按正文个数累计。
int32_t ifb_dict_convert(const IfbDict *dict, IfbSession *state, const uint8_t *input,
                         size_t len, IfbBuffer *words, IfbBuffer *codes);

// 每项依次为键的字节数（小端 u32）、UTF-8 键、时间（小端 i64）、固定和删除（各一字节 0/1）。
// 合并时先放左侧再放右侧，返回保留项在输入中的下标（小端 u32）。摘要返回 16 字节小写十六进制。
int32_t ifb_pins_merge(const uint8_t *input, size_t len, int64_t now_ms, IfbBuffer *out);
int32_t ifb_pins_digest(const uint8_t *input, size_t len, IfbBuffer *out);

// 以上计算均以 0 表示成功。每个成功返回的缓冲区复制后在原结构上释放一次。
void ifb_buffer_free(IfbBuffer *out);

#ifdef __cplusplus
}
#endif
