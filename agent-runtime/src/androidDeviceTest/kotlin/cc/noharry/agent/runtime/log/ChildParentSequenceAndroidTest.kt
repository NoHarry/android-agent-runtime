package cc.noharry.agent.runtime.log

import androidx.test.runner.AndroidJUnit4
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
internal class ChildParentSequenceTestOnAndroid : ChildParentSequenceTest() {
    override val driver: StoreDriver = AndroidDriver
}
