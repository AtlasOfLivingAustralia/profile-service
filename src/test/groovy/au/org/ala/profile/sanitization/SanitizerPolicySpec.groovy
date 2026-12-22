package au.org.ala.profile.sanitization

import au.org.ala.profile.sanitizer.SanitizerPolicy
import spock.lang.Specification
import spock.lang.Unroll

@Unroll
class SanitizerPolicySpec extends Specification {

    SanitizerPolicy policy = new SanitizerPolicy()

    def "Policy should #name"() {
        expect:
        output == policy.sanitize(input)

        where:
        name << [
            "remove script tags",
            "remove click handlers",
            "allow font attributes"
        ]

        input << [
            '<div>hello<script>alert(1);</script></div>',
            '<div onclick="alert(1);">1</div>',
            '<p><font face="Comic Sans" size="12" color="#aaa">surprise</font></p>'
        ]

        output << [
            '<div>hello</div>',
            '<div>1</div>',
            '<p><font face="Comic Sans" size="12" color="#aaa">surprise</font></p>'
        ]

    }

    def "Policy should preserve CKEditor table markup and caption"() {
        given:
        String input = '''
        <figure class="table" style="width:75%;">
            <table style="background-color:hsl(150, 75%, 60%);border-style:dotted;">
                <tbody>
                    <tr>
                        <td>Species A</td>
                        <td style="text-align:center;">Woodland</td>
                        <td>NSW</td>
                    </tr>
                </tbody>
            </table>
            <figcaption>TEST CAPTION</figcaption>
        </figure>
    '''

        when:
        String output = policy.sanitize(input)

        then:
        output.contains('<figure')
        output.contains('class="table"')
        output.contains('<table')
        output.contains('width:75%')
        output.contains('background-color:')
        output.contains('border-style:dotted')
        output.contains('text-align:center')
        output.contains('<figcaption>TEST CAPTION</figcaption>')
    }

    def "Policy should remove unsafe attributes from CKEditor table markup"() {
        given:
        String input = '''
        <figure class="table" onclick="return false;">
            <table>
                <tbody>
                    <tr><td>Species A</td></tr>
                </tbody>
            </table>
            <figcaption ng-click="test()">
                TEST CAPTION
            </figcaption>
            <script>alert(1);</script>
        </figure>
    '''

        when:
        String output = policy.sanitize(input)

        then:
        output.contains('class="table"')
        output.contains('<figcaption>')
        output.contains('TEST CAPTION')
        !output.contains('onclick')
        !output.contains('ng-click')
        !output.contains('<script')
    }

    def "Policy should remove unsupported CSS classes from figure elements"() {
        given:
        String input = '''
        <figure class="unsupported-class">
            <table>
                <tbody>
                    <tr><td>Species A</td></tr>
                </tbody>
            </table>
        </figure>
    '''

        when:
        String output = policy.sanitize(input)

        then:
        output.contains('<table')
        !output.contains('unsupported-class')
    }
}
