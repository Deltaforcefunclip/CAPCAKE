package com.kanzz.editor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64

/**
 * Template tengkorak bawaan yang diambil dari frame gameplay uji 1:1.
 * Latar dihilangkan sehingga hanya siluet tengkorak yang dipakai untuk matching.
 */
internal object ActionCutSkullTemplate {
    private const val PNG_BASE64 =
        "iVBORw0KGgoAAAANSUhEUgAAADIAAAAyCAAAAAA7VNdtAAABwUlEQVR42t1Vy2nEMBDVeraCgGDAHSwsDKSN1BDYJlJEmggspInUEBCoBgUJBLkvSCgH2bK0Hn9yTHSyhnme39MbIf7POTA2kFC+o4+bEJAg32S5+oubg1oAkjI2pHKCVYSwhjir2n8PCNU9IIM+sXI6tmmxvwMUuFAQnDUXJKUU9Bl+h0gpKNxfyHAscWF6s4yow3TszLkWMJ1ZzasO0200mEmiQGpibWB2Fd9k1u1+JiVKt6tfzRkhD68Pv4V8v3xveJb3eWwMg7nKMltAgvAXf0f+6BGEf3K54Sgh+2dHeT3BXAWAbOkjIOmQUtDU5/kC2WR6jpUTXYFsw97eTJCOrXB78vMoqELNRFRhIYq8nmDkqHBOFKbyUYDsWDAg6Zsm0jdNfY8A+GgTU778uKWUgjWKSNlgCYBssGa4cxAgO6rW6JDJne8VZBqlczlhwLF30SMM94VGjmGKoDQWrmPRudhOqBnTdKkE1j+/n2DSVCEEVux0z35dLoM1xkxbI+gl8ed2RV4XZ1jbSPeg7aWUeV+L/jqAWQC8fq8NiOHJkdEF9yUG5kYf3fYSF0KAxEFt/cXPn91h9RXGjZ3/588PxUk9ivXUKYUAAAAASUVORK5CYII="

    fun create(): Bitmap {
        val bytes = Base64.decode(PNG_BASE64, Base64.DEFAULT)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: error("Template tengkorak bawaan gagal dimuat.")
    }
}
