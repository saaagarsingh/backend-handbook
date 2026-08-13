//TIP To <b>Run</b> code, press <shortcut actionId="Run"/> or
// click the <icon src="AllIcons.Actions.Execute"/> icon in the gutter.
public class Main {
    public static void main(String[] args) {
        int x = 10;
        int y = 20;

        System.out.println(longest("bbbccc"));
    }

    private static int longest(String s){
        if(s.length() == 1) return 1;
        int left = 0, right = 1;
        int max = Integer.MIN_VALUE;
        while(right < s.length()){
            if(s.charAt(left) != s.charAt(right)){
                left++;
            }

            max = Math.max(max, right - left+1);
            right++;
        }

        return max;
    }
}