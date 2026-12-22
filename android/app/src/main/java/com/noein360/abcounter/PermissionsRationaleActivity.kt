package com.noein360.abcounter

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/** ヘルスコネクトの許可画面から開かれる、データの使い道の説明 */
class PermissionsRationaleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            setPadding(48, 96, 48, 48)
            textSize = 16f
            text = "腹筋カウンターは、腹筋ローラーをやった時間と回数を、" +
                "筋トレの記録としてヘルスコネクトに書き込みます。" +
                "読み取りや、ほかの目的での利用はしません。データは外部に送りません。"
        })
    }
}
