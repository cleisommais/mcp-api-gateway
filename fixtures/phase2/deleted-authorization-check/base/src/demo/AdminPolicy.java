package demo;
public class AdminPolicy {
    @RequiresRole("ADMIN")
    public void deleteAccount(String accountId) { repository.delete(accountId); }
}
