package demo;
public class CheckoutController {
    private final PriceCatalog catalog = new PriceCatalog();
    public long totalForOneItem() { return catalog.unitPriceCents() * 100; }
}
