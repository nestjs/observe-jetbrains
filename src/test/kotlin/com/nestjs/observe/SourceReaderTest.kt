package com.nestjs.observe

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.nestjs.observe.ide.readClasses
import com.nestjs.observe.ide.readRoutingSetup

/** WebStorm's reading of a file against the TypeScript compiler's. */
class SourceReaderTest : BasePlatformTestCase() {
    private fun parse(text: String) =
        myFixture.configureByText("file.ts", text)

    fun `test reads every class as the extension does`() {
        for (source in Parity.sources + Parity.root.getAsJsonObject("example")) {
            val text = source["text"].asString
            val expected = Parity.classesOf(source)
            val actual = readClasses(parse(text))
            assertEquals(expected.joinToString("\n"), actual.joinToString("\n"))
        }
    }

    fun `test reads every setup as the extension does`() {
        for (entry in Parity.setups) {
            assertEquals(entry["text"].asString, Parity.setupOf(entry), readRoutingSetup(parse(entry["text"].asString)))
        }
    }

    fun `test keeps reading a file that is half typed`() {
        val classes = readClasses(
            parse(
                """
                @Controller('orders')
                export class OrdersController {
                  @Get(':id')
                  findOne(@Param('id') id: string) { return this.orders. }
                  @Post()
                  create(
                """,
            ),
        )
        assertEquals("OrdersController", classes.single().name)
        assertTrue(classes.single().methods.any { it.name == "findOne" })
    }
}
