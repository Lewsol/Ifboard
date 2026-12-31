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
} IfbCodes;

// 两段 UTF-8 输入只在调用期间借用，长度为零时指针可为空。out 由调用者提供。
// 返回 0 表示成功，count 为去重前条数，零条时 data 为空指针且 len 为零。
// 非零表示参数错误或内部失败，禁止覆盖或删除原码表。
int32_t ifb_codes_build(const uint8_t *input, size_t input_len,
                        const uint8_t *place, size_t place_len, IfbCodes *out);

// 成功后复制数据，在原结构上调用一次。释放后清空结构，不可另存指针释放。
void ifb_buffer_free(IfbCodes *out);

#ifdef __cplusplus
}
#endif
