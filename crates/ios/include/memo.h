#ifndef MEMO_IOS_H
#define MEMO_IOS_H

#include <stddef.h>
#include <stdint.h>

typedef struct {
    uint8_t *ptr;
    size_t len;
    size_t cap;
} MemoBytes;

/* Calls memo_native::call(request, data). Free the returned buffer with memo_free. */
MemoBytes memo_call(
    const uint8_t *req_ptr,
    size_t req_len,
    const uint8_t *data_ptr,
    size_t data_len,
    uint8_t has_data
);

void memo_free(MemoBytes buf);

#endif
